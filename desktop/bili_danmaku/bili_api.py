"""Bilibili live HTTP API client with WBI signing and buvid3 management."""

from __future__ import annotations

import asyncio
import hashlib
import logging
import time
import urllib.parse
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Any

import aiohttp

from .config import format_cookie_header

LOGGER = logging.getLogger(__name__)

DEFAULT_USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)

MIXIN_KEY_ENC_TAB = [
    46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49,
    33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40,
    61, 26, 17, 0, 1, 60, 51, 30, 4, 22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11,
    36, 20, 34, 44, 52,
]

CST = timezone(timedelta(hours=8))


class BiliApiError(RuntimeError):
    """Raised when a Bilibili API call returns an unexpected error."""

    def __init__(self, endpoint: str, code: int | str, message: str = "") -> None:
        super().__init__(f"{endpoint} failed: code={code}, message={message}")
        self.endpoint = endpoint
        self.code = code
        self.message = message


@dataclass(slots=True)
class RoomStatus:
    """Normalized live status snapshot for a room."""

    room_id: int
    uid: int
    user_name: str
    title: str
    area: str
    parent_area: str
    live_status: int  # 0=offline, 1=live, 2=carousel/replay
    live_start_time: datetime | None
    cover_url: str = ""


@dataclass(slots=True)
class DanmuHost:
    """WebSocket host entry returned by getDanmuInfo."""

    host: str
    port: int
    wss_port: int
    ws_port: int

    def wss_url(self) -> str:
        return f"wss://{self.host}:{self.wss_port}/sub"


@dataclass(slots=True)
class DanmuInfo:
    """WebSocket connection token and candidate servers."""

    token: str
    hosts: list[DanmuHost]


def compute_mixin_key(img_url: str, sub_url: str) -> str:
    """Derive 32-character WBI mixin_key from nav img_url and sub_url."""
    img_key = img_url.rsplit("/", 1)[-1].split(".", 1)[0]
    sub_key = sub_url.rsplit("/", 1)[-1].split(".", 1)[0]
    orig = img_key + sub_key
    if len(orig) < 64:
        raise ValueError("Invalid WBI key lengths from nav endpoint")
    return "".join(orig[idx] for idx in MIXIN_KEY_ENC_TAB)[:32]


def sign_wbi(params: dict[str, Any], mixin_key: str, wts: int | None = None) -> str:
    """Sign query parameters using Bilibili WBI algorithm and return encoded query string."""
    signed: dict[str, str] = {}
    for k, v in params.items():
        if v is None:
            continue
        cleaned = "".join(ch for ch in str(v) if ch not in "!'()*")
        signed[str(k)] = cleaned
    signed["wts"] = str(int(time.time()) if wts is None else int(wts))
    ordered = dict(sorted(signed.items()))
    qs = urllib.parse.urlencode(ordered, quote_via=urllib.parse.quote)
    w_rid = hashlib.md5((qs + mixin_key).encode("utf-8")).hexdigest()
    return f"{qs}&w_rid={w_rid}"


def parse_live_time(value: Any) -> datetime | None:
    """Parse Bilibili live_time (Unix seconds or 'YYYY-MM-DD HH:MM:SS' CST) into UTC datetime."""
    if value is None:
        return None
    if isinstance(value, (int, float)):
        if value > 1_000_000_000:
            return datetime.fromtimestamp(float(value), tz=timezone.utc)
        return None
    text = str(value).strip()
    if not text or text.startswith("0000-00-00"):
        return None
    if text.lstrip("-").isdigit():
        num = int(text)
        if num > 1_000_000_000:
            return datetime.fromtimestamp(float(num), tz=timezone.utc)
        return None
    try:
        dt = datetime.strptime(text, "%Y-%m-%d %H:%M:%S")
        return dt.replace(tzinfo=CST).astimezone(timezone.utc)
    except ValueError:
        return None


def parse_danmu_info_data(
    data: dict[str, Any],
    *,
    list_key: str = "host_list",
    fallback_wss_port: int = 2245,
) -> DanmuInfo:
    """Parse getDanmuInfo or Danmu/getConf data into deduplicated DanmuInfo."""
    token = str(data.get("token") or "")
    alt_key = "host_server_list" if list_key == "host_list" else "host_list"
    raw_hosts = data.get(list_key) or data.get(alt_key) or []
    hosts: list[DanmuHost] = []
    seen: set[tuple[str, int]] = set()
    for item in raw_hosts:
        if not isinstance(item, dict) or not item.get("host"):
            continue
        host_name = str(item["host"]).strip()
        wss_port = int(item.get("wss_port", fallback_wss_port))
        key = (host_name, wss_port)
        if host_name and key not in seen:
            seen.add(key)
            hosts.append(
                DanmuHost(
                    host=host_name,
                    port=int(item.get("port", 2243)),
                    wss_port=wss_port,
                    ws_port=int(item.get("ws_port", 2244)),
                )
            )
    if all(h.host != "broadcastlv.chat.bilibili.com" for h in hosts):
        hosts.append(
            DanmuHost(
                host="broadcastlv.chat.bilibili.com",
                port=2243,
                wss_port=fallback_wss_port,
                ws_port=2244,
            )
        )
    return DanmuInfo(token=token, hosts=hosts)


def parse_play_info(data):
    streams = ((data.get("playurl_info") or {}).get("playurl") or {}).get("stream") or []
    candidates = {}
    for stream in streams:
        if stream.get("protocol_name") != "http_stream":
            continue
        for fmt in stream.get("format") or []:
            if fmt.get("format_name") != "flv":
                continue
            for codec in fmt.get("codec") or []:
                name, base = codec.get("codec_name"), codec.get("base_url") or ""
                if name not in ("avc", "hevc") or not base.startswith("/"):
                    continue
                qn = int(codec.get("current_qn") or 0)
                for entry in codec.get("url_info") or []:
                    url = (entry.get("host") or "") + base + (entry.get("extra") or "")
                    parts = urllib.parse.urlsplit(url)
                    if parts.scheme not in ("http", "https") or not parts.hostname or parts.username is not None:
                        continue
                    result = candidates.setdefault((name, qn), dict(codec_name=name, current_qn=qn,
                        accept_qn=codec.get("accept_qn") or [], urls=[]))
                    if url not in result["urls"]:
                        result["urls"].append(url)
    return next((v for (name, _), v in candidates.items() if name == "avc"), next(iter(candidates.values()), None))

class BiliApiClient:
    """Async Bilibili live HTTP client managing buvid3, WBI keys, and optional user cookies."""

    def __init__(self, cookies: dict[str, str] | None = None) -> None:
        self._user_cookies: dict[str, str] = dict(cookies or {})
        self._buvid3: str = self._user_cookies.get("buvid3", "")
        self._buvid4: str = self._user_cookies.get("buvid4", "")
        self._mixin_key: str = ""
        self._wbi_fetched_at: float = 0.0
        self._auth_uid: int = self._extract_cookie_uid()
        self._session: aiohttp.ClientSession | None = None
        self._auth_lock = asyncio.Lock()

    def replace_cookies(self, cookies):
        # Reconnects and quality retries should use the latest account, including logout.
        self._user_cookies = dict(cookies)
        self._auth_uid = self._extract_cookie_uid()
        self._buvid3 = cookies.get("buvid3", "")
        self._buvid4 = cookies.get("buvid4", "")
        self._mixin_key = ""

    def _extract_cookie_uid(self) -> int:
        dede = self._user_cookies.get("DedeUserID", "")
        return int(dede) if dede.isdigit() else 0

    @property
    def auth_uid(self) -> int:
        return self._auth_uid

    @property
    def buvid3(self) -> str:
        return self._buvid3

    @property
    def has_user_login_cookie(self) -> bool:
        return bool(self._user_cookies.get("SESSDATA"))

    async def __aenter__(self) -> "BiliApiClient":
        await self.start()
        return self

    async def __aexit__(self, *_exc: object) -> None:
        await self.close()

    async def start(self) -> None:
        if self._session is None or self._session.closed:
            headers = {
                "User-Agent": DEFAULT_USER_AGENT,
                "Referer": "https://live.bilibili.com/",
                "Origin": "https://live.bilibili.com",
            }
            timeout = aiohttp.ClientTimeout(total=15)
            # Disable aiohttp's internal cookie jar so only explicit Cookie headers are sent.
            self._session = aiohttp.ClientSession(
                headers=headers,
                timeout=timeout,
                trust_env=True,
                cookie_jar=aiohttp.DummyCookieJar(),
            )

    async def close(self) -> None:
        if self._session is not None and not self._session.closed:
            await self._session.close()
        self._session = None

    async def ws_connect(self, url: str) -> aiohttp.ClientWebSocketResponse:
        """Open a WebSocket connection using the shared HTTP client session."""
        await self.start()
        assert self._session is not None
        return await self._session.ws_connect(url, heartbeat=None, receive_timeout=None)

    def _build_cookie_header(self) -> str:
        merged = dict(self._user_cookies)
        if self._buvid3 and "buvid3" not in merged:
            merged["buvid3"] = self._buvid3
        if self._buvid4 and "buvid4" not in merged:
            merged["buvid4"] = self._buvid4
        return format_cookie_header(merged)

    async def _request_json(
        self,
        method: str,
        url: str,
        *,
        json_body: dict[str, Any] | None = None,
        include_cookies: bool = True,
    ) -> dict[str, Any]:
        await self.start()
        assert self._session is not None
        headers: dict[str, str] = {}
        if include_cookies:
            cookie_header = self._build_cookie_header()
            if cookie_header:
                headers["Cookie"] = cookie_header
        async with self._session.request(method, url, json=json_body, headers=headers) as resp:
            resp.raise_for_status()
            return await resp.json(content_type=None)

    async def ensure_buvid(self, force_refresh: bool = False) -> str:
        """Ensure a valid buvid3 token exists (from user Cookie or finger/spi)."""
        if self._user_cookies.get("buvid3") and not force_refresh:
            self._buvid3 = self._user_cookies["buvid3"]
            return self._buvid3
        if self._buvid3 and not force_refresh:
            return self._buvid3

        payload = await self._request_json(
            "GET",
            "https://api.bilibili.com/x/frontend/finger/spi",
            include_cookies=False,
        )
        if payload.get("code") != 0:
            raise BiliApiError("finger/spi", payload.get("code", -1), str(payload.get("message", "")))
        data = payload.get("data") or {}
        b3 = str(data.get("b_3") or "")
        b4 = str(data.get("b_4") or "")
        if not b3:
            raise BiliApiError("finger/spi", -1, "Missing b_3 in response")
        self._buvid3 = b3
        if b4:
            self._buvid4 = b4
        return self._buvid3

    async def ensure_wbi(self, force_refresh: bool = False) -> str:
        """Fetch and cache WBI mixin_key (valid 6 hours)."""
        now = time.monotonic()
        if self._mixin_key and not force_refresh and (now - self._wbi_fetched_at) < 6 * 3600:
            return self._mixin_key

        async with self._auth_lock:
            now = time.monotonic()
            if self._mixin_key and not force_refresh and (now - self._wbi_fetched_at) < 6 * 3600:
                return self._mixin_key

            await self.ensure_buvid(force_refresh=force_refresh)
            payload = await self._request_json(
                "GET",
                "https://api.bilibili.com/x/web-interface/nav",
                include_cookies=True,
            )
            data = payload.get("data") or {}
            wbi_img = data.get("wbi_img") or {}
            img_url = str(wbi_img.get("img_url") or "")
            sub_url = str(wbi_img.get("sub_url") or "")
            if not img_url or not sub_url:
                raise BiliApiError("web-interface/nav", payload.get("code", -1), str(payload.get("message", "")))

            self._mixin_key = compute_mixin_key(img_url, sub_url)
            self._wbi_fetched_at = time.monotonic()

            if payload.get("code") == 0 and data.get("isLogin") and data.get("mid"):
                self._auth_uid = int(data["mid"])
            elif not self._auth_uid:
                self._auth_uid = self._extract_cookie_uid()
            elif not self._user_cookies.get("SESSDATA"):
                self._auth_uid = 0

            return self._mixin_key

    # Verified account details are the only identity fields exposed to the UI.
    async def get_nav_user(self):
        resp = await self._request_json("GET", "https://api.bilibili.com/x/web-interface/nav")
        user = resp.get("data") or {}
        if resp.get("code") != 0 or not user.get("isLogin"):
            return dict(logged_in=False, uname="", uid=0, vip_type=0)
        return dict(logged_in=True, uname=str(user.get("uname") or ""), uid=int(user.get("mid") or 0),
                    vip_type=int(user.get("vipType") or (user.get("vip") or {}).get("type") or 0))

    async def fetch_following_live_rooms(self, max_pages=4):
        if not self.has_user_login_cookie or not (await self.get_nav_user())["logged_in"]:
            raise ValueError("请先登录 B 站或从手机同步有效的 Cookie")
        endpoint = "https://api.live.bilibili.com/xlive/web-ucenter/user/following"
        rooms = {}
        for page in range(1, max_pages + 1):
            obj = await self._request_json("GET", f"{endpoint}?page={page}&page_size=30")
            if obj.get("code") != 0:
                raise ValueError("关注列表获取失败，请检查登录状态后重试")
            data = obj.get("data") or {}
            rows = data.get("list") or data.get("rooms") or []
            before = len(rooms)
            for row in rows:
                try:
                    rid = int(row.get("roomid") or row.get("room_id") or 0)
                    if rid > 0:
                        rooms[rid] = dict(room_id=rid, uid=int(row.get("uid") or row.get("mid") or 0),
                            uname=str(row.get("uname") or ""), title=str(row.get("title") or ""),
                            live_status=int(row.get("live_status") or row.get("is_live") or 0),
                            face=str(row.get("face") or ""), area_name=str(row.get("area_name") or ""))
                except (ValueError, TypeError, AttributeError):
                    continue
            if len(rooms) == before or data.get("has_more") == 0 or data.get("total_page", max_pages) == page:
                break
        return sorted(rooms.values(), key=lambda r: r["live_status"] != 1)

    async def get_room_play_info(self, room_id, qn=10000):
        endpoint = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo"
        for quality in dict.fromkeys((qn, 400, 250, 150, 80)):
            if quality > qn:
                continue
            params = dict(room_id=room_id, protocol="0,1", format="0,1,2", codec="0,1", qn=quality,
                          platform="web", ptype=8, dolby=5, panorama=1)
            try:
                query = sign_wbi(params, await self.ensure_wbi())
            except (BiliApiError, aiohttp.ClientError, TimeoutError):
                query = urllib.parse.urlencode(params)
            resp = await self._request_json("GET", endpoint + "?" + query)
            if resp.get("code") in (-352, -412, -101):
                break
            if resp.get("code") == 0:
                data = resp.get("data") or {}
                selected = parse_play_info(data)
                if selected:
                    return selected
                if data.get("live_status") == 0:
                    break
        raise ValueError("暂无可用的 FLV 直播流，请检查开播状态与登录权限")

    async def room_init(self, room_id: int) -> dict[str, Any]:
        """Resolve short/long room_id and basic room state."""
        payload = await self._request_json(
            "GET",
            f"https://api.live.bilibili.com/room/v1/Room/room_init?id={int(room_id)}",
            include_cookies=True,
        )
        if payload.get("code") != 0:
            raise BiliApiError("room_init", payload.get("code", -1), str(payload.get("message", "")))
        return payload.get("data") or {}

    async def get_room_info(self, room_id: int) -> dict[str, Any]:
        """Fetch live room metadata (title, area, live_status, live_time)."""
        payload = await self._request_json(
            "GET",
            f"https://api.live.bilibili.com/room/v1/Room/get_info?room_id={int(room_id)}",
            include_cookies=True,
        )
        if payload.get("code") != 0:
            raise BiliApiError("Room/get_info", payload.get("code", -1), str(payload.get("message", "")))
        return payload.get("data") or {}

    async def get_anchor_name(self, uid: int) -> str:
        """Fetch anchor display name by UID."""
        payload = await self._request_json(
            "GET",
            f"https://api.live.bilibili.com/live_user/v1/Master/info?uid={int(uid)}",
            include_cookies=True,
        )
        if payload.get("code") != 0:
            raise BiliApiError("Master/info", payload.get("code", -1), str(payload.get("message", "")))
        return str(((payload.get("data") or {}).get("info") or {}).get("uname") or "")

    async def get_room_status(self, room_id: int, fallback_uname: str = "") -> RoomStatus:
        """Fetch complete normalized RoomStatus for a single room."""
        data = await self.get_room_info(room_id)
        real_room_id = int(data.get("room_id") or room_id)
        uid = int(data.get("uid") or 0)
        uname = fallback_uname
        if not uname and uid:
            try:
                uname = await self.get_anchor_name(uid)
            except Exception as exc:  # noqa: BLE001
                LOGGER.warning("Failed to resolve anchor name for uid=%s: %s", uid, exc)
        return RoomStatus(
            room_id=real_room_id,
            uid=uid,
            user_name=uname or str(uid or real_room_id),
            title=str(data.get("title") or ""),
            area=str(data.get("area_name") or ""),
            parent_area=str(data.get("parent_area_name") or ""),
            live_status=int(data.get("live_status") or 0),
            live_start_time=parse_live_time(data.get("live_time")),
            cover_url=str(data.get("user_cover") or data.get("keyframe") or data.get("cover") or ""),
        )

    async def get_status_by_uids(self, uids: list[int]) -> dict[int, RoomStatus]:
        """Batch fetch live status for multiple anchor UIDs."""
        clean_uids = [int(u) for u in dict.fromkeys(uids) if u]
        if not clean_uids:
            return {}
        payload = await self._request_json(
            "POST",
            "https://api.live.bilibili.com/room/v1/Room/get_status_info_by_uids",
            json_body={"uids": clean_uids},
            include_cookies=True,
        )
        if payload.get("code") != 0:
            raise BiliApiError(
                "get_status_info_by_uids",
                payload.get("code", -1),
                str(payload.get("message", "")),
            )
        raw_map = payload.get("data") or {}
        statuses: dict[int, RoomStatus] = {}
        for uid_key, info in raw_map.items():
            if not isinstance(info, dict):
                continue
            uid = int(info.get("uid") or uid_key)
            statuses[uid] = RoomStatus(
                room_id=int(info.get("room_id") or 0),
                uid=uid,
                user_name=str(info.get("uname") or uid),
                title=str(info.get("title") or ""),
                area=str(info.get("area_v2_name") or info.get("area_name") or ""),
                parent_area=str(info.get("area_v2_parent_name") or ""),
                live_status=int(info.get("live_status") or 0),
                live_start_time=parse_live_time(info.get("live_time")),
            )
        return statuses

    async def get_danmu_conf_fallback(self, room_id: int) -> DanmuInfo:
        """Fallback to room/v1/Danmu/getConf when WBI getDanmuInfo is risk-gated (-352/-403)."""
        payload = await self._request_json(
            "GET",
            f"https://api.live.bilibili.com/room/v1/Danmu/getConf?room_id={int(room_id)}",
            include_cookies=True,
        )
        code = payload.get("code")
        if code != 0:
            raise BiliApiError("Danmu/getConf", code if code is not None else -1, str(payload.get("message", "")))
        info = parse_danmu_info_data(payload.get("data") or {}, list_key="host_server_list", fallback_wss_port=443)
        if not info.token:
            raise BiliApiError("Danmu/getConf", -1, "Missing token in getConf fallback response")
        return info

    async def get_danmu_info(self, room_id: int) -> DanmuInfo:
        """Fetch WBI-signed danmaku WebSocket token and host list, falling back to getConf on -352/-403."""
        last_err: BiliApiError | None = None
        for attempt in range(2):
            mixin_key = await self.ensure_wbi(force_refresh=(attempt > 0))
            qs = sign_wbi({"id": int(room_id), "type": 0}, mixin_key)
            url = f"https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo?{qs}"
            payload = await self._request_json("GET", url, include_cookies=True)
            code = payload.get("code")
            if code == 0:
                return parse_danmu_info_data(payload.get("data") or {}, list_key="host_list", fallback_wss_port=2245)
            last_err = BiliApiError("getDanmuInfo", code if code is not None else -1, str(payload.get("message", "")))
            if code in (-352, -403) and attempt == 0:
                LOGGER.warning("getDanmuInfo returned code=%s, refreshing WBI/buvid3 and retrying", code)
                continue
            break

        if last_err is not None and last_err.code in (-352, -403):
            try:
                info = await self.get_danmu_conf_fallback(room_id)
                LOGGER.info("Using Danmu/getConf fallback after getDanmuInfo code=%s for room=%s", last_err.code, room_id)
                return info
            except Exception as exc:  # noqa: BLE001
                LOGGER.warning("Danmu/getConf fallback also failed for room=%s: %s", room_id, exc)
        assert last_err is not None
        raise last_err

    async def get_popular_live_rooms(self, limit: int = 10) -> list[dict[str, Any]]:
        """Return currently live public rooms from Bilibili live webMain/getList (for diagnostics/smoke tests)."""
        await self.ensure_buvid()
        payload = await self._request_json(
            "GET",
            "https://api.live.bilibili.com/xlive/web-interface/v1/webMain/getList?platform=web",
            include_cookies=True,
        )
        rooms: list[dict[str, Any]] = []
        if payload.get("code") == 0:
            data = payload.get("data") or {}
            seen: set[int] = set()
            for bucket in ("recommend_room_list", "ranking_list"):
                for item in data.get(bucket) or []:
                    rid = item.get("roomid")
                    if rid and int(rid) not in seen:
                        seen.add(int(rid))
                        rooms.append(item)
        if not rooms:
            rec = await self._request_json(
                "GET",
                f"https://api.live.bilibili.com/room/v1/room/get_user_recommend?page=1&page_size={max(1, limit)}",
                include_cookies=True,
            )
            if rec.get("code") == 0 and isinstance(rec.get("data"), list):
                rooms.extend(rec["data"])
        rooms.sort(key=lambda r: int(r.get("online") or 0), reverse=True)
        return rooms[:limit]
