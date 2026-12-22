"""Hub recording supervisor. All mutable room state lives on one asyncio loop."""
import asyncio
from contextlib import contextmanager
from dataclasses import asdict
from datetime import datetime, timezone
from functools import wraps
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import threading
import time

from .bili_api import BiliApiClient
from .config import AppConfig, RoomConfig, load_config, parse_cookie_string, format_cookie_header
from .room_worker import RoomWorker
from .video_recorder import LiveVideoRecorder
from .xml_writer import XmlSessionWriter, _atomic_write_json, recover_orphaned_sessions, STAGING_DIR_NAME

DEFAULTS = dict(record_danmaku=True, record_video=False, video_quality_qn=10000,
                video_format="flv", video_split_mb=2048, video_min_free_mb=1024)
GUEST = dict(logged_in=False, uname="", uid=0, vip_type=0)


def room_number(value):
    m = re.fullmatch(r"(?:(?:https?://)?live\.bilibili\.com/(?:blanc/)?)?([1-9]\d{0,9})(?:[/?#].*)?", str(value).strip())
    if not m or int(m[1]) > 2147483647:
        raise ValueError("请输入有效的直播间号或直播链接")
    return int(m[1])


def on_loop(fn):
    @wraps(fn)
    def run(self, *args, **kwargs):
        return asyncio.run_coroutine_threadsafe(fn(self, *args, **kwargs), self.loop).result()
    return run


@contextmanager
def session_lock(folder):
    """An OS lock survives neither a crash nor process exit. Never recover another Hub's writer."""
    staging = folder / STAGING_DIR_NAME
    staging.mkdir(parents=True, exist_ok=True)
    with (staging / "desktop.lock").open("a+b") as lock:
        lock.seek(0)
        if os.name == "nt":
            import msvcrt
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(lock.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


def scan_sessions(folder):
    for staging in folder.glob("桌面_*/.recording"):
        if staging.resolve().parent.parent != folder or staging.is_symlink() or staging.parent.is_symlink():
            continue
        if not any(staging.glob("*.meta.json")):
            continue
        try:
            with session_lock(staging.parent):
                recover_orphaned_sessions(staging.parent)
        except OSError:
            continue
    return sorted(folder.glob("桌面_*/*.session.json"), key=lambda p:p.stat().st_mtime)[-12:]


class Monitor:
    def __init__(self, engine, room):
        self.engine, self.room = engine, room
        self.stop = asyncio.Event()
        self.writer = self.video = self.worker = None
        self.error = ""
        self.force_video = False
        self.tracks = None
        self.task = asyncio.create_task(self.run())

    async def run(self):
        while not self.stop.is_set():
            try:
                async with BiliApiClient(self.engine.cfg.load_cookies()) as api:
                    status = await api.get_room_status(self.room.room_id, self.room.alias)
                    self.engine.statuses[self.room.room_id] = status
                    self.error = ""
                    if status.live_status == 1 and not self.stop.is_set():
                        await self.broadcast(status, api)
            except Exception:
                self.error = "录制或状态查询失败，稍后重试"
            try:
                await asyncio.wait_for(self.stop.wait(), self.engine.cfg.poll_interval_sec)
            except TimeoutError:
                pass

    async def broadcast(self, status, api):
        cfg = self.engine.cfg
        folder = cfg.output_dir / f"桌面_{status.room_id}_{time.time_ns()}"
        with session_lock(folder):
            await self._tracks(status, api, folder)

    def enable_takeover(self):
        self.force_video = True
        if self.writer and self.tracks is not None and not self.video:
            self.video = LiveVideoRecorder(self.writer, self.worker.api, dict(self.engine.prefs))
            self.tracks.append(asyncio.create_task(self.video.run()))

    async def _tracks(self, status, api, folder):
        cfg = self.engine.cfg
        prefs = dict(self.engine.prefs)
        live = status.live_start_time or datetime.now(timezone.utc)
        self.writer = writer = XmlSessionWriter.open_or_resume(folder, room_id=status.room_id,
            uid=status.uid, user_name=status.user_name, room_title=status.title, area=status.area,
            parent_area=status.parent_area, live_start_utc=live)
        self.worker = worker = RoomWorker(self.room, cfg, api, self.stop, use_batch_poller=False)
        self.tracks = tracks = []
        try:
            if prefs["record_video"] or self.force_video:
                self.video = LiveVideoRecorder(writer, api, prefs)
                tracks.append(asyncio.create_task(self.video.run()))
            if prefs["record_danmaku"]:
                await worker._run_session_loop(writer, live)
            else:
                strikes = 0
                while not await worker._sleep_or_stop(cfg.live_check_interval_sec):
                    current, strikes, ended, restart = await worker._check_stream_alive(writer, live, strikes)
                    if current:
                        self.engine.statuses[self.room.room_id] = current
                    if ended or restart:
                        break
        finally:
            self.tracks = None
            self.force_video = False
            for track in tracks:
                track.cancel()
            await asyncio.gather(*tracks, return_exceptions=True)
            video, self.video, self.writer, self.worker = self.video, None, None, None
            self.engine.total_danmaku += writer.meta.counts.get("d", 0)
            self.engine.total_bytes += video.bytes if video else 0
            try:
                if video:
                    await video.finish()
            finally:
                path = await asyncio.to_thread(writer.finalize)
                self.engine.remember(path.with_suffix(".session.json"))
                self.engine.statuses.pop(self.room.room_id, None)

    def snapshot(self):
        video, writer = self.video, self.writer
        return dict(recording=bool(writer), danmaku_connected=bool(self.worker and self.worker.authenticated), recording_video=bool(video and video.file),
            duration_sec=int(elapsed(writer)) if writer else 0,
            danmaku_count=writer.meta.counts.get("d",0) if writer else 0,
            sc_count=writer.meta.counts.get("sc",0) if writer else 0,
            video_bytes=video.bytes if video else 0, bitrate_kbps=video.bitrate if video else 0,
            segment_count=len(writer.meta.segments) if writer else 0,
            error=(video.error if video else "") or self.error)


def elapsed(writer):
    return max(0, time.time() - datetime.fromisoformat(writer.meta.record_start_time).timestamp())


class DesktopEngine:
    def __init__(self, config_path=None):
        self.path = Path(config_path or Path(__file__).resolve().parents[1] / "config.json").resolve()
        self.raw = json.loads(self.path.read_text(encoding="utf-8-sig")) if self.path.exists() else {}
        self.cfg = load_config(self.path) if self.path.exists() else AppConfig(
            base_dir=self.path.parent, output_dir=self.path.parent/"output", cookie_file=self.path.parent/"cookie.txt")
        self.prefs = {k: self.raw.get(k, v) for k, v in DEFAULTS.items()}
        self.rooms = {r.room_id: r for r in self.cfg.rooms}
        self.active, self.statuses, self.recent = {}, {}, {}
        self.account = dict(GUEST)
        self.generation = 0
        self.all = False
        self.total_danmaku = self.total_bytes = 0
        self.lock = asyncio.Lock()
        self.loop = asyncio.new_event_loop()
        self.thread = threading.Thread(target=self._run, name="desktop-recorder", daemon=True)
        self.thread.start()

    def _run(self):
        asyncio.set_event_loop(self.loop)
        self.loop.run_forever()
        pending = asyncio.all_tasks(self.loop)
        for task in pending:
            task.cancel()
        self.loop.run_until_complete(asyncio.gather(*pending, return_exceptions=True))
        self.loop.run_until_complete(self.loop.shutdown_default_executor())
        self.loop.close()

    def close(self):
        if self.thread.is_alive():
            self.stop_all()
            self.loop.call_soon_threadsafe(self.loop.stop)
            self.thread.join()

    def remember(self, path):
        if path.is_symlink() or path.parent.is_symlink() or path.resolve().parent.parent != self.cfg.output_dir:
            return
        key = hashlib.sha256(str(path).encode()).hexdigest()[:20]
        self.recent[key] = path
        if len(self.recent) > 12:
            del self.recent[next(iter(self.recent))]

    @on_loop
    async def initialize(self):
        folder = self.cfg.output_dir
        for path in await asyncio.to_thread(scan_sessions, folder):
            self.remember(path)
        if self.cfg.load_cookies():
            asyncio.create_task(self._verify())

    def _save(self):
        self.cfg.rooms = list(self.rooms.values())
        self.raw.update(self.prefs, rooms=[asdict(r) for r in self.cfg.rooms])
        _atomic_write_json(self.path, self.raw)

    async def _verify(self):
        generation = self.generation
        try:
            async with BiliApiClient(self.cfg.load_cookies()) as api:
                user = await api.get_nav_user()
        except Exception:
            user = dict(GUEST, verify_failed=True)
        if generation == self.generation:
            self.account = {k:user.get(k,v) for k,v in GUEST.items()}
            self.account.update(source=self.raw.get("account_source","manual"),
                                verify_failed=bool(user.get("verify_failed")))
        return self.account

    async def _cookie(self, value, source):
        if not isinstance(value, str) or len(value) > 32768 or any(ord(c) < 32 for c in value):
            raise ValueError("Cookie 格式无效")
        cookies = parse_cookie_string(value)
        if source and not cookies.get("SESSDATA"):
            raise ValueError("请填写完整的 B 站 Cookie")
        file = self.cfg.cookie_file
        file.parent.mkdir(parents=True, exist_ok=True)
        tmp = file.with_suffix(file.suffix + ".tmp")
        try:
            tmp.write_text(format_cookie_header(cookies), encoding="utf8")
            os.replace(tmp, file)
        finally:
            tmp.unlink(missing_ok=True)
        for monitor in self.active.values():
            if monitor.worker:
                monitor.worker.api.replace_cookies(cookies)
        self.generation += 1
        self.cfg.cookie = self.raw["cookie"] = ""
        self.raw["account_source"] = source
        self.account = dict(GUEST)
        self._save()
        if cookies:
            await self._verify()
        return self.account

    @on_loop
    async def set_cookie(self, value=None):
        async with self.lock:
            return await self._cookie(value or "", "" if value is None else "manual")

    @on_loop
    async def following(self):
        try:
            async with BiliApiClient(self.cfg.load_cookies()) as api:
                return await api.fetch_following_live_rooms()
        except Exception:
            raise ValueError("无法获取关注，请检查网络或重新登录 B 站") from None

    @on_loop
    async def refresh_rooms(self):
        limit = asyncio.Semaphore(4)
        async with BiliApiClient(self.cfg.load_cookies()) as api:
            async def refresh(room):
                async with limit:
                    try:
                        self.statuses[room.room_id] = await api.get_room_status(room.room_id, room.alias)
                    except Exception:
                        return False
                    return True
            results = await asyncio.gather(*(refresh(r) for r in self.rooms.values()))
        return dict(ok=True, failed=results.count(False))

    async def _reconcile(self, wanted):
        retiring = [m for rid,m in self.active.items() if rid not in wanted]
        for m in retiring:
            m.stop.set()
        if retiring:
            await asyncio.gather(*(m.task for m in retiring))
            for m in retiring:
                self.active.pop(m.room.room_id, None)
        for rid in wanted - self.active.keys():
            self.active[rid] = Monitor(self, self.rooms[rid])

    async def _commit(self, rooms):
        enabled = {rid for rid,r in rooms.items() if r.enabled}
        self.rooms = rooms
        self._save()
        await self._reconcile(enabled if self.all else enabled.intersection(self.active))

    @on_loop
    async def start_all(self):
        async with self.lock:
            wanted = {rid for rid,r in self.rooms.items() if r.enabled}
            if not wanted:
                raise ValueError("请先添加并启用直播间")
            self.cfg.output_dir.mkdir(parents=True, exist_ok=True)
            self.all = True
            await self._reconcile(wanted)

    @on_loop
    async def stop_all(self):
        async with self.lock:
            self.all = False
            await self._reconcile(set())

    @on_loop
    async def takeover(self, room_id, alias=""):
        rid = room_number(room_id)
        async with self.lock:
            room = self.rooms.get(rid, RoomConfig(rid, alias=alias))
            room.enabled = True
            await self._commit({**self.rooms, rid: room})
            await self._reconcile(set(self.active) | {rid})
            m = self.active[rid]
            m.enable_takeover()
        # Do not block Stop or other rooms while waiting for the first keyframe.
        for _ in range(150):
            if m.stop.is_set() or self.active.get(rid) is not m:
                raise ValueError("电脑录制已停止，手机继续录制")
            if m.video and m.video.ready.is_set():
                return
            await asyncio.sleep(.2)
        m.force_video = False
        raise ValueError("电脑尚未收到视频关键帧，手机继续录制，稍后可重试接力")

    @staticmethod
    def _parse_rooms(rows):
        rooms = {}
        for row in rows:
            rid = room_number(row["room_id"])
            uid = row.get("uid")
            if uid is not None and not str(uid).isdigit():
                raise ValueError("主播编号无效")
            rooms[rid] = RoomConfig(rid, int(uid) if uid else None,
                str(row.get("alias") or row.get("uname") or "")[:80], bool(row.get("enabled",True)))
        return rooms

    def add_room(self, room_id_or_url, alias=""):
        return self.add_rooms_batch([dict(room_id=room_id_or_url, alias=alias)])

    @on_loop
    async def add_rooms_batch(self, rooms):
        async with self.lock:
            new = self._parse_rooms(rooms)
            added = len(new.keys() - self.rooms.keys())
            await self._commit({**self.rooms, **{k:v for k,v in new.items() if k not in self.rooms}})
            return dict(rooms_added=added, rooms_total=len(self.rooms))

    @on_loop
    async def toggle_room(self, room_id, enabled):
        async with self.lock:
            rid = room_number(room_id)
            self.rooms[rid].enabled = bool(enabled)
            await self._commit(self.rooms)

    @on_loop
    async def remove_room(self, room_id):
        async with self.lock:
            rid = room_number(room_id)
            await self._commit({k:v for k,v in self.rooms.items() if k != rid})
            self.statuses.pop(rid, None)

    def _prefs(self, changes):
        prefs = {**self.prefs, **{k:v for k,v in changes.items() if k in DEFAULTS}}
        if (not all(type(prefs[k]) is bool for k in ("record_video","record_danmaku"))
                or not (prefs["record_video"] or prefs["record_danmaku"])
                or prefs["video_format"] not in ("flv","mp4")
                or type(prefs["video_quality_qn"]) is not int or not 1 <= prefs["video_quality_qn"] <= 30000
                or type(prefs["video_split_mb"]) is not int or not 1 <= prefs["video_split_mb"] <= 102400
                or type(prefs["video_min_free_mb"]) is not int or prefs["video_min_free_mb"] < 1):
            raise ValueError("请检查录制参数或分段大小")
        return prefs

    @on_loop
    async def update_prefs(self, **changes):
        async with self.lock:
            prefs = self._prefs(changes)
            if changes.get("output_dir"):
                folder = (self.path.parent / changes["output_dir"]).resolve()
                folder.mkdir(parents=True, exist_ok=True)
                if folder != self.cfg.output_dir:
                    self.recent.clear()
                self.cfg.output_dir = folder
                self.raw["output_dir"] = str(folder)
            self.prefs = prefs
            self._save()

    @on_loop
    async def import_sync(self, data, request, mode):
        async with self.lock:
            rows = data.get("rooms", [])
            include = request.body["want_rooms"] and data.get("rooms_included", bool(rows))
            new = self._parse_rooms(rows) if include else {}
            added = len(new.keys() - self.rooms.keys())
            changes = data.get("record_prefs", {}) if include else {}
            if not changes.get("record_video",self.prefs["record_video"]) and not self.prefs["record_danmaku"]:
                changes = dict(changes, record_danmaku=True)
            prefs = self._prefs({k:v for k,v in changes.items() if k in
                ("record_danmaku","record_video","video_format","video_quality_qn","video_split_mb")})
            cookie = data.get("cookie") if request.body["want_cookie"] else ""
            if cookie:
                await self._cookie(cookie, "phone")
            if include:
                self.prefs = prefs
                await self._commit(new if mode=="overwrite" else {**new, **self.rooms})
            return dict(state="approved", rooms_added=added, rooms_total=len(self.rooms),
                cookie_synced=bool(cookie), uname=self.account["uname"], uid=self.account["uid"])

    @on_loop
    async def bookmark_now(self, room_id, label=""):
        monitor = self.active.get(room_number(room_id))
        if not monitor or not monitor.writer:
            raise ValueError("当前房间尚未开录")
        writer = monitor.writer
        t = elapsed(writer)
        writer.meta.bookmarks.append(dict(time_sec=t, start_sec=max(0,t-45), end_sec=t+15,
                                          title=str(label or "精彩时刻")[:80]))
        writer.flush_meta()

    @on_loop
    async def split_now(self, room_id):
        m = self.active.get(room_number(room_id))
        if not m or not m.video:
            raise ValueError("当前没有录制视频")
        m.video.split_now()

    @on_loop
    async def snapshot(self, phone_rooms=()):
        phone = {r["room_id"]:r for r in phone_rooms if r.get("live") and type(r.get("room_id")) is int}
        rooms = []
        for rid in dict.fromkeys([*phone, *self.rooms]):
            r = self.rooms.get(rid)
            status = self.statuses.get(rid)
            m = self.active.get(rid)
            stats = m.snapshot() if m else dict(recording=False, danmaku_connected=False, recording_video=False, duration_sec=0,
                danmaku_count=0, sc_count=0, video_bytes=0, bitrate_kbps=0, segment_count=0, error="")
            rooms.append(dict(room_id=rid, enabled=bool(r and r.enabled), configured=bool(r), monitoring=bool(m),
                alias=(r and r.alias) or phone.get(rid,{}).get("alias") or getattr(status,"user_name","") or f"直播间 {rid}",
                title=(m.writer.meta.room_title if m and m.writer else phone.get(rid,{}).get("title") or getattr(status,"title","")),
                live_status=1 if rid in phone or stats["recording"] else getattr(status,"live_status",0),
                cover_url=getattr(status,"cover_url",""), phone_recording=rid in phone, **stats))
        folder = self.cfg.output_dir
        try:
            free = shutil.disk_usage(folder if folder.exists() else self.path.parent).free
        except OSError:
            free = 0
        return dict(running=bool(self.active), rooms=rooms, disk_free_bytes=free, account=self.account,
            total_danmaku=self.total_danmaku + sum(r["danmaku_count"] for r in rooms),
            total_video_bytes=self.total_bytes + sum(r["video_bytes"] for r in rooms),
            prefs=dict(self.prefs, output_dir=str(folder)),
            recent_sessions=[dict(key=k,name=p.name.removesuffix(".session.json")) for k,p in
                reversed(self.recent.items()) if p.is_file()][:6])
