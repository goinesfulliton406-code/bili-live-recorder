"""Clip workspace. Keep input resolution and output destinations on the Hub side."""
from dataclasses import asdict, dataclass, replace
import math
import os
from pathlib import Path
import re
import secrets
import tempfile
import threading
from xml.etree.ElementTree import ParseError

from .. import danmaku_tools as tools
from ..relay import destination
from .transfers import downloaded


def number(value, low, high):
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not low <= value <= high:
        raise ValueError("数值超出范围")
    return value


def flag(data, name, default):
    value = data.get(name, default)
    if type(value) is not bool:
        raise ValueError("开关值无效")
    return value


def style(data):
    return dict(font_size=int(number(data.get("font_size", 60), 28, 96)),
                lanes=int(number(data.get("lanes", 8), 1, 16)),
                enable_emotes=flag(data, "emotes", True), include_sc=flag(data, "sc", True),
                hide_pure_emote=flag(data, "hide_pure", False))


def output_dir(session):
    directory = session.xml.parent / "切片输出"
    if directory.resolve() != directory or directory.is_symlink():
        raise ValueError("输出路径无效")
    directory.mkdir(exist_ok=True)
    return directory


def save(session, suffix, content):
    folder = output_dir(session)
    for i in range(10000):
        path = folder / (session.xml.stem + (f"_{i}" if i else "") + suffix)
        try:
            with path.open("xb") as file:
                file.write(content)
            return dict(path=str(path), name=path.name)
        except FileExistsError:
            continue
    raise ValueError("同名文件过多，请整理输出目录")


def match_video(path):
    stem = re.sub(r"_p\d+$", "", path.stem, flags=re.I)
    for xml in (path.with_suffix(".xml"), path.with_name(stem + ".xml")):
        if xml.is_file() and not xml.is_symlink():
            return tools.associated_session(xml)
    for manifest in path.parent.glob("*.json"):
        if manifest.is_symlink() or not (manifest.name == "session.json" or manifest.name.endswith(".session.json")):
            continue
        try:
            session = tools.load_session(manifest)
        except (OSError, ValueError, KeyError, TypeError, AttributeError):
            continue
        if session.video == path or any(p["video_file"] == path.name for p in session.data.get("segments", [])):
            return session
    return None


@dataclass
class Material:
    path: Path
    session: tools.Session
    doc: tools.DanmakuDocument
    preset: str
    highlights: list
    bookmarks: list
    uid: str

    @classmethod
    def read(cls, path, preset, video=None):
        from . import OPENABLE
        if path.is_symlink() or path.suffix.lower() not in OPENABLE or not path.is_file():
            raise ValueError("请选择本机的场次、弹幕或视频文件")
        path = path.resolve()
        if path.suffix.lower() == ".json":
            s = tools.load_session(path)
        elif path.suffix.lower() == ".xml":
            s = tools.associated_session(path)
        else:
            s = match_video(path)
            if not s:
                # A video can be opened first and paired with a separate XML later.
                s = tools.Session(None, path, [], 0, {})
            s.video = path
        if video:
            if video.is_symlink() or not video.is_file():
                raise ValueError("无效视频文件")
            if s.data.get("segments"):
                raise ValueError("分卷场次请按清单文件名补齐视频")
            s.video = video
        if s.video and s.video.is_symlink():
            raise ValueError("关联视频路径无效")
        doc = tools.load_danmaku_xml(s.xml) if s.xml else tools.parse_danmaku_xml_text("<i/>")
        if not s.xml:
            doc.duration_sec = tools.probe_video_duration(path) or 0
        if doc.duration_sec >= 360000 or abs(s.offset) >= 360000:
            raise ValueError("素材时间轴超出支持范围")
        preset = preset or s.data.get("analysis_preset", "standard")
        report = tools.analyze_highlights(doc, preset=preset, top_n=5)
        # Session offsets may be more accurate than the XML metadata.
        for moment in report.moments:
            moment.display_start_sec = max(0, moment.xml_start_sec - s.offset)
            moment.display_end_sec = max(0, moment.xml_end_sec - s.offset)
        report.record_offset_sec = s.offset
        return cls(path, s, doc, preset, tools.report_clips(report), [c for c in s.clips if c.manual],
                   secrets.token_hex(8))

    def payload(self):
        s, doc = self.session, self.doc
        duration = max(1, doc.duration_sec - s.offset)
        step = max(1, math.ceil(duration / 420))
        bins = [0] * math.ceil(duration / step)
        for d in doc.danmakus:
            if d.time_sec >= s.offset:
                bins[min(len(bins)-1, int((d.time_sec-s.offset)//step))] += 1

        def row(c):
            return dict(asdict(c), warning=tools.route_clip(s, c).warning)

        return dict(loaded=True, uid=self.uid, path=str(self.path), xml=str(s.xml or ""),
                    video=str(s.video or ""), manifest=bool(s.data), preset=self.preset,
                    title=doc.metadata.room_title or s.data.get("room_title") or self.path.stem,
                    user=doc.metadata.user_name or s.data.get("user_name", ""), offset=s.offset,
                    ffmpeg=bool(tools.find_ffmpeg()), duration=duration, bins=bins, bucket_sec=step,
                    stats=dict(danmaku=len(doc.danmakus), sc=len(doc.super_chats),
                               gifts=doc.gift_count, emotes=doc.image_emote_count),
                    sc=[dict(time_sec=max(0, sc.time_sec-s.offset), price=sc.price_raw,
                             user=sc.user, message=sc.message) for sc in doc.super_chats],
                    chapters=[dict(time_sec=t, title=title) for t, title in tools.chapters(s.data)],
                    gaps=[dict(start_sec=g["video_start_sec"], end_sec=g["video_end_sec"])
                          for g in s.data.get("gaps", [])],
                    highlights=[row(c) for c in self.highlights], bookmarks=[row(c) for c in self.bookmarks])


class Workbench:
    def __init__(self, hub):
        self.hub = hub
        self.current = None
        self.sources = {}
        self.preview = None
        self.lock = threading.Lock()
        self.cancel = threading.Event()
        self.status = dict(state="idle", progress=0, message="")

    @property
    def running(self):
        return self.status["state"] == "running"

    def recorded(self):
        if self.hub._recording:
            engine = self.hub.recording.engine
            for key, path in engine.recent.copy().items():
                if not path.is_symlink() and not path.parent.is_symlink() and path.resolve().parent.parent == engine.cfg.output_dir:
                    yield key, path

    def resolve(self, data):
        from . import pick
        h = self.hub
        if data.get("pick") is True:
            with h.picking:
                picked = pick("file", h.folder)
            return Path(picked) if picked else None
        if "id" in data:
            item = h.items[data["id"]]
            if not downloaded(h.folder, item):
                raise ValueError("请先下载该素材")
            return destination(h.folder, item)[0]
        if "key" in data:
            key = data["key"]
            if key == "input" and h.initial:
                return h.initial
            if key in h.recent:
                return h.recent[key]
            return dict(self.recorded())[key]
        if "source" in data:
            return self.sources[data["source"]].xml
        if "path" in data:
            if not isinstance(data["path"], str) or data["path"].startswith(("\\", "//")):
                raise ValueError("请选择本机文件")
            return Path(data["path"])
        raise ValueError("请选择素材")

    def load(self, data):
        path = self.resolve(data)
        if path is None:
            return dict(loaded=False)
        video = None
        if data.get("pair"):
            if not self.current:
                raise ValueError("请先选择素材")
            if path.suffix.lower() == ".xml" and self.current.session.video:
                video = self.current.session.video
            elif path.suffix.lower() in (".mp4", ".flv", ".mov", ".mkv", ".ts") and self.current.session.xml:
                video, path = path, self.current.session.xml
            else:
                raise ValueError("请分别选择 XML 和对应视频")
        elif self.current and path == self.current.path and data.get("preset") and not self.current.session.data.get("segments"):
            video = self.current.session.video
        try:
            material = Material.read(path, data.get("preset"), video)
            result = material.payload()
        except (ParseError, OSError, AttributeError, IndexError) as exc:
            raise ValueError("无法读取素材，请检查场次清单、XML 与关联文件") from exc
        self.current = material
        self.preview = None
        return result

    def search(self, data, s):
        if not isinstance(data["query"], str):
            raise ValueError("请输入关键词")
        query = data["query"].strip()
        scope = data.get("scope", "current")
        if not query or len(query) > 200 or scope not in ("current", "all"):
            raise ValueError("请输入有效的关键词和搜索范围")
        paths = {s.xml: s}
        if scope == "all":
            self.hub.local_files()
            for p in [*self.hub.recent.values(), *dict(self.recorded()).values()]:
                if p.suffix.lower() == ".xml":
                    paths.setdefault(p, None)
                elif p.suffix.lower() == ".json":
                    try:
                        other = tools.load_session(p)
                        paths.setdefault(other.xml, other)
                    except (OSError, ValueError, KeyError, TypeError, AttributeError):
                        continue
        results = []
        for hit in tools.search_xml(paths, query, limit=200):
            source = paths.get(hit.session.xml) or hit.session
            key = ""
            if source.xml != s.xml:
                key = str(source.xml)
                self.sources[key] = source
            clip = hit.clip()
            results.append(dict(source=key, name=source.xml.stem, time_sec=hit.sec, user=hit.user,
                                body=hit.body, sc=hit.sc, before=hit.before, after=hit.after,
                                start_sec=clip.start_sec, end_sec=clip.end_sec,
                                warning=tools.route_clip(source, replace(clip, source=None)).warning))
        return dict(results=results)

    def clips(self, data):
        rows = data["clips"]
        if not isinstance(rows, list) or not 1 <= len(rows) <= 500:
            raise ValueError("请勾选 1 至 500 个片段")
        clips = []
        for row in rows:
            if not isinstance(row, dict):
                raise ValueError("无效切片")
            c = tools.Clip.from_row(row, bool(row.get("manual")))
            if row.get("source"):
                c = replace(c, source=self.sources[row["source"]])
            clips.append(c)
        return clips

    def run_burn(self, s, options):
        def progress(fraction, message):
            self.status = dict(state="running", progress=fraction or 0, message=message)

        try:
            folder = output_dir(s)
            results = tools.batch_burn(s, folder, progress_cb=progress, cancel_event=self.cancel, **options)
            self.status = dict(state="complete", progress=1, message=f"已完成 {len(results)} 个片段",
                               paths=[str(path) for path, _ in results], folder=str(folder))
        except Exception as exc:
            cancelled = self.cancel.is_set()
            self.status = dict(state="cancelled" if cancelled else "error", progress=0,
                               message="已取消压制" if cancelled else str(exc)[:300])

    def start(self, s, options):
        if not tools.find_ffmpeg():
            raise ValueError("未检测到 FFmpeg，请安装后重试")
        for i, c in enumerate(s.clips, 1):
            warning = tools.route_clip(s, c).warning
            if warning:
                raise ValueError(f"第 {i} 段{warning}，请调整时间或补齐视频")
        with self.lock:
            if self.running:
                raise ValueError("已有压制任务正在运行")
            self.cancel.clear()
            self.status = dict(state="running", progress=0, message="准备压制…")
            threading.Thread(target=self.run_burn, args=(s, options), daemon=True).start()
            return self.status

    def post(self, action, data):
        if action == "load":
            return self.load(data)
        if action == "burn-cancel":
            with self.lock:
                if self.running:
                    self.cancel.set()
            return self.status
        m = self.current
        if not m or ("uid" in data and data["uid"] != m.uid):
            raise ValueError("请重新载入素材")
        if action == "open-dir":
            folder = self.status.get("folder") if data.get("burn") else None
            os.startfile(folder or output_dir(m.session))
            return dict(ok=True)
        if not m.session.xml:
            raise ValueError("请关联弹幕 XML")
        s = replace(m.session, offset=number(data.get("offset", m.session.offset), -359999, 359999))
        if action == "search":
            return self.search(data, s)
        if action == "recap":
            with tempfile.TemporaryDirectory() as tmp:
                png = Path(tmp) / "recap.png"
                tools.recap_card(m.doc, png, m.highlights + m.bookmarks, s.offset, s.data, m.preset)
                self.preview = (m.uid, png.read_bytes())
            return dict(preview="/api/clip/recap-preview")
        if action == "save-recap":
            preview = self.preview
            if not preview or preview[0] != m.uid:
                raise ValueError("请重新生成战报")
            return save(s, "_战报.png", preview[1])
        if action in ("export-edl", "timeline"):
            clips = self.clips(data)
            if action == "timeline":
                return dict(text=tools.timeline(clips, s.data))
            edl = tools.cmx_edl(clips, s.video, data.get("fps", 30), s)
            return save(s, ".edl", edl.encode("utf-8-sig"))
        if action in ("export-ass", "burn"):
            options = style(data)
            start = data.get("start_sec", data.get("start"))
            end = data.get("end_sec", data.get("end"))
            if start is not None or end is not None:
                start = number(start, 0, 359999)
                end = number(end, 0, 359999)
                if start >= end:
                    raise ValueError("终点须晚于起点")
            if action == "export-ass":
                result = tools.convert_xml_to_ass(m.doc, time_offset_sec=s.offset,
                                                  start_sec=start, end_sec=end, **options)
                return save(s, ".ass", result.ass_content.encode("utf-8-sig"))
            if "clips" in data:
                clips = self.clips(data)
            elif start is not None:
                clips = [tools.Clip(start, start, end, "当前片段")]
            else:
                raise ValueError("请选择压制区间")
            return self.start(replace(s, clips=clips), options)

