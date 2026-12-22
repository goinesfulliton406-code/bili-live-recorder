"""Direct FLV capture. A segment starts with codec configuration and a random access frame."""
import asyncio
from datetime import datetime
import os
from pathlib import Path
import shutil
import subprocess
import time

import aiohttp

from .bili_api import DEFAULT_USER_AGENT
from .danmaku_tools import find_ffmpeg

MB = 1024 ** 2


def remux(path):
    ffmpeg = find_ffmpeg()
    if not ffmpeg:
        return path
    target = path.with_suffix(".mp4")
    temp = path.with_suffix(".partial.mp4")
    if target.exists() or temp.exists():
        return path
    try:
        result = subprocess.run([ffmpeg, "-nostdin", "-n", "-i", str(path), "-c", "copy",
                                 "-movflags", "+faststart", str(temp)], timeout=1800,
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if result.returncode == 0 and temp.stat().st_size:
            temp.rename(target)
            return target
    except (OSError, subprocess.TimeoutExpired):
        pass
    finally:
        if not target.exists():
            try:
                temp.unlink(missing_ok=True)
            except OSError:
                pass
    return path


def timestamp(header):
    return (header[7] << 24) | int.from_bytes(header[4:7], "big")


class DiskFull(OSError):
    pass


class LiveVideoRecorder:
    def __init__(self, writer, api, prefs):
        self.writer, self.api, self.prefs = writer, api, prefs
        self.meta = writer.meta
        self.folder = Path(writer.output_dir)
        self.start = datetime.fromisoformat(self.meta.record_start_time).timestamp()
        self.offset = self.start - datetime.fromisoformat(self.meta.live_start_time).timestamp()
        self.prefix = f"live_{self.meta.room_id}_{int(self.start * 1000)}"
        self.limit = prefs["video_split_mb"] * MB
        self.bytes = self.bitrate = 0
        self.file = None
        self.split = False
        self.error = ""
        self.ready = asyncio.Event()
        self.closed = []
        self.last_check = self.last_bytes = 0
        self.seq = {}
        self.header = b"FLV\x01\x05\x00\x00\x00\x09\x00\x00\x00\x00"

    def split_now(self):
        if not self.file:
            raise ValueError("尚未收到可截断的视频")
        self.split = True

    def _guard(self):
        if shutil.disk_usage(self.folder).free < self.prefs.get("video_min_free_mb", 1024) * MB:
            raise DiskFull()

    def _write(self, data):
        self.file.write(data)
        self.bytes += len(data)

    def _tag(self, kind, data, ms):
        self._write(bytes([kind]) + len(data).to_bytes(3, "big") + (ms & 0xffffff).to_bytes(3, "big")
                    + bytes([ms >> 24, 0, 0, 0]) + data + (11 + len(data)).to_bytes(4, "big"))

    def _open(self, ts, wall, continuous):
        self._guard()
        parts = self.meta.segments
        index = len(parts) + 1
        name = f"{self.prefix}_p{index:02d}.flv"
        file = (self.folder / name).open("xb")
        prev = parts[-1]["xml_end_sec"] if parts else self.offset
        start = prev if continuous else max(prev, self.offset + wall - self.start)
        if start - prev > 0.05:
            self.meta.gaps.append(dict(start_sec=prev, end_sec=start, video_start_sec=prev-self.offset,
                video_end_sec=start-self.offset, reason="断流重连" if parts else "等待首帧"))
        parts.append(dict(index=index, video_file=name, xml_start_sec=start, xml_end_sec=start+.001,
                          video_duration_sec=.001, record_offset_sec=start))
        self.file, self.base, self.split = file, ts, False
        self._write(self.header)
        for kind in (9, 8):
            if kind in self.seq:
                self._tag(kind, self.seq[kind], 0)

    def _duration(self, ts):
        ms = (ts - self.base) & 0xffffffff
        if ms > 0x7fffffff:
            ms = 0  # Audio can lead the first video packet slightly.
        part = self.meta.segments[-1]
        part["video_duration_sec"] = max(part["video_duration_sec"], ms / 1000)
        part["xml_end_sec"] = part["xml_start_sec"] + part["video_duration_sec"]
        return ms

    def feed(self, kind, data, ts, wall=None):
        if kind not in (8, 9) or len(data) < 2:
            return
        video = kind == 9
        sequence = data[1] == 0 and ((data[0] & 15) in (7, 12) if video else data[0] >> 4 == 10)
        if sequence:
            self.seq[kind] = data
        key = video and data[0] >> 4 == 1 and data[1] == 1 and 9 in self.seq
        if key and (not self.file or self.split or self.limit and self.file.tell() >= self.limit):
            continuous = self.file is not None
            if continuous:
                self._duration(ts)
                self.close_segment()
            self._open(ts, time.time() if wall is None else wall, continuous)
        if not self.file:
            return
        self._tag(kind, data, self._duration(ts))
        now = time.monotonic()
        if now - self.last_check >= 2 or self.bytes - self.last_bytes >= 8 * MB:
            self._guard()
            self.file.flush()
            self.writer.flush_meta()
            self.bitrate = round((self.bytes - self.last_bytes) * .008 / max(.001, now - self.last_check))
            self.last_check, self.last_bytes = now, self.bytes
        self.error = ""
        self.ready.set()

    def close_segment(self):
        if self.file:
            file, self.file = self.file, None
            self.bitrate = 0
            self.ready.clear()
            file.close()
            self.closed.append(self.meta.segments[-1])
            self.writer.flush_meta()

    async def consume(self, reader):
        head = await reader.readexactly(9)
        n = int.from_bytes(head[5:], "big")
        if head[:4] != b"FLV\x01" or not 9 <= n <= 4096:
            raise ValueError("无效 FLV")
        self.header = head + await reader.readexactly(n - 9 + 4)
        self.seq.clear()
        try:
            while True:
                h = await reader.readexactly(11)
                length = int.from_bytes(h[1:4], "big")
                payload = await reader.readexactly(length + 4)
                if int.from_bytes(payload[-4:], "big") != length + 11:
                    raise ValueError("FLV 标签不完整")
                self.feed(h[0], payload[:-4], timestamp(h))
        finally:
            self.close_segment()

    async def run(self):
        delay = 1
        rid = self.meta.room_id
        timeout = aiohttp.ClientTimeout(total=None, sock_connect=10, sock_read=20)
        headers = {"Referer": f"https://live.bilibili.com/{rid}", "User-Agent": DEFAULT_USER_AGENT}
        async with aiohttp.ClientSession(headers=headers, timeout=timeout, cookie_jar=aiohttp.DummyCookieJar()) as client:
            while True:
                before = self.bytes
                try:
                    self._guard()
                    info = await self.api.get_room_play_info(rid, self.prefs["video_quality_qn"])
                    for url in info["urls"]:
                        try:
                            async with client.get(url, allow_redirects=False) as resp:
                                if resp.status == 200:
                                    await self.consume(resp.content)
                        except (aiohttp.ClientError, TimeoutError, asyncio.IncompleteReadError, ValueError):
                            continue
                except DiskFull:
                    self.error = "磁盘空间不足，已暂停视频"
                    await asyncio.sleep(30)
                    continue
                except Exception:
                    pass
                self.error = "视频断流，正在重连"
                delay = 1 if self.bytes > before else min(delay * 2, 60)
                await asyncio.sleep(delay)

    async def finish(self):
        self.close_segment()
        if self.prefs["video_format"] == "mp4":
            for part in self.closed:
                path = self.folder / part["video_file"]
                target = await asyncio.to_thread(remux, path)
                if path != target:
                    part["video_file"] = target.name
                    self.writer.flush_meta()
                    try:
                        path.unlink()
                    except OSError:
                        pass
