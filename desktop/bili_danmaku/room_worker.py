"""Per-room live state machine, WebSocket danmaku stream, and reconnect logic."""

from __future__ import annotations

import asyncio
import logging
import time
from datetime import datetime, timezone
from pathlib import Path

import aiohttp

from .bili_api import BiliApiClient, DanmuInfo, RoomStatus
from .config import AppConfig, RoomConfig
from .parser import (
    DanmakuEvent,
    GiftEvent,
    RoomChangeEvent,
    StreamStateEvent,
    SuperChatEvent,
    parse_live_command,
)
from .protocol import (
    OP_AUTH_REPLY,
    OP_HEARTBEAT_REPLY,
    OP_SEND_MSG_REPLY,
    build_auth_packet,
    build_heartbeat_packet,
    unpack_packets,
)
from .xml_writer import XmlSessionWriter, make_session_key

LOGGER = logging.getLogger(__name__)


class RoomWorker:
    """Monitors and records a single Bilibili live room without downloading video."""

    def __init__(
        self,
        room_cfg: RoomConfig,
        app_cfg: AppConfig,
        api: BiliApiClient,
        stop_event: asyncio.Event,
        *,
        use_batch_poller: bool = True,
    ) -> None:
        self.room_cfg = room_cfg
        self.app_cfg = app_cfg
        self.api = api
        self.stop_event = stop_event
        self.use_batch_poller = use_batch_poller

        self.real_room_id: int = int(room_cfg.room_id)
        self.uid: int | None = room_cfg.uid
        self.user_name: str = room_cfg.alias
        self.is_recording: bool = False
        self.authenticated = False
        self.reconnect_count: int = 0
        self.last_finalized_path: Path | None = None

        self._active_writer: XmlSessionWriter | None = None
        self._polled_status: RoomStatus | None = None
        self._online_wakeup = asyncio.Event()
        self._force_reconnect_event = asyncio.Event()

    def notify_status(self, status: RoomStatus) -> None:
        """Receive a batch-polled status snapshot from the supervisor."""
        self._polled_status = status
        if status.room_id:
            self.real_room_id = status.room_id
        if status.user_name and not self.user_name:
            self.user_name = status.user_name
        if status.live_status == 1:
            self._online_wakeup.set()

    def force_reconnect(self) -> None:
        """Request an immediate WebSocket drop + reconnect (for testing or recovery)."""
        self._force_reconnect_event.set()

    async def resolve_identity(self) -> None:
        """Resolve real room_id, anchor uid, and anchor display name."""
        try:
            init_data = await self.api.room_init(self.room_cfg.room_id)
            if init_data.get("room_id"):
                self.real_room_id = int(init_data["room_id"])
            if init_data.get("uid"):
                self.uid = int(init_data["uid"])
            if not self.user_name and self.uid:
                self.user_name = await self.api.get_anchor_name(self.uid)
            LOGGER.info(
                "Initialized room %s (real_room_id=%s, uid=%s, anchor=%s)",
                self.room_cfg.room_id,
                self.real_room_id,
                self.uid,
                self.user_name or "unknown",
            )
        except Exception as exc:  # noqa: BLE001
            LOGGER.warning("Identity resolution deferred for room %s: %s", self.room_cfg.room_id, exc)

    async def _sleep_or_stop(self, seconds: float) -> bool:
        """Sleep up to `seconds`, returning True early if stop_event was triggered."""
        if self.stop_event.is_set():
            return True
        try:
            await asyncio.wait_for(self.stop_event.wait(), timeout=seconds)
            return True
        except asyncio.TimeoutError:
            return False

    async def _wait_until_live(self) -> RoomStatus | None:
        """Wait in OFFLINE state until the room transitions to live_status == 1."""
        while not self.stop_event.is_set():
            if self._polled_status is not None and self._polled_status.live_status == 1:
                self._online_wakeup.clear()
                self._polled_status = None
                try:
                    status = await self.api.get_room_status(self.real_room_id, self.user_name)
                    if status.live_status == 1:
                        return status
                except Exception as exc:  # noqa: BLE001
                    LOGGER.warning("Room %s live pre-check failed: %s", self.real_room_id, exc)

            if self.use_batch_poller and self.uid:
                self._online_wakeup.clear()
                wait_timeout = max(60.0, self.app_cfg.poll_interval_sec * 3.0)
                done, pending = await asyncio.wait(
                    [
                        asyncio.create_task(self._online_wakeup.wait()),
                        asyncio.create_task(self.stop_event.wait()),
                    ],
                    timeout=wait_timeout,
                    return_when=asyncio.FIRST_COMPLETED,
                )
                for task in pending:
                    task.cancel()
                await asyncio.gather(*pending, return_exceptions=True)
                if self.stop_event.is_set():
                    return None
                if done and self._polled_status is not None:
                    continue

            # Direct fallback poll (when standalone or batch poller hasn't delivered recently)
            try:
                status = await self.api.get_room_status(self.real_room_id, self.user_name)
                if status.uid and not self.uid:
                    self.uid = status.uid
                if status.user_name and not self.user_name:
                    self.user_name = status.user_name
                if status.live_status == 1:
                    return status
            except Exception as exc:  # noqa: BLE001
                LOGGER.warning("Direct poll error for room %s: %s", self.real_room_id, exc)

            if await self._sleep_or_stop(self.app_cfg.poll_interval_sec):
                return None

        return None

    async def run(self) -> None:
        """Run the OFFLINE <-> RECORDING loop until stop_event is set."""
        if not self.room_cfg.enabled:
            LOGGER.info("Room %s is disabled; skipping", self.room_cfg.room_id)
            return

        await self.resolve_identity()

        while not self.stop_event.is_set():
            status = await self._wait_until_live()
            if status is None or self.stop_event.is_set():
                break

            await self._record_broadcast(status)

    async def _record_broadcast(self, initial_status: RoomStatus) -> None:
        """Record one live broadcast session with automatic WS reconnects."""
        current_status = initial_status
        while not self.stop_event.is_set():
            live_start_utc = current_status.live_start_time or datetime.now(timezone.utc)
            anchor_name = current_status.user_name or self.user_name or str(current_status.uid or self.real_room_id)
            writer = XmlSessionWriter.open_or_resume(
                self.app_cfg.output_dir,
                room_id=current_status.room_id or self.real_room_id,
                uid=current_status.uid or self.uid or 0,
                user_name=anchor_name,
                room_title=current_status.title,
                area=current_status.area,
                parent_area=current_status.parent_area,
                live_start_utc=live_start_utc,
            )
            self._active_writer = writer
            self.is_recording = True
            LOGGER.info(
                "Started recording room=%s (%s) title=%r session=%s",
                writer.meta.room_id,
                writer.meta.user_name,
                writer.meta.room_title,
                make_session_key(writer.meta.room_id, live_start_utc),
            )

            next_status: RoomStatus | None = None
            try:
                next_status = await self._run_session_loop(writer, live_start_utc)
            finally:
                self.is_recording = False
                self._active_writer = None
                try:
                    final_path = writer.finalize(datetime.now(timezone.utc))
                    self.last_finalized_path = final_path
                    LOGGER.info(
                        "Finalized XML %s (d=%d, sc=%d, gift=%d)",
                        final_path,
                        writer.meta.counts.get("d", 0),
                        writer.meta.counts.get("sc", 0),
                        writer.meta.counts.get("gift", 0),
                    )
                except Exception as exc:  # noqa: BLE001
                    LOGGER.exception("Failed to finalize XML for room %s: %s", self.real_room_id, exc)

            if next_status is None or self.stop_event.is_set():
                break
            current_status = next_status

    async def _run_session_loop(
        self,
        writer: XmlSessionWriter,
        session_live_start: datetime,
    ) -> RoomStatus | None:
        """Keep WebSocket connected across transient drops until stream ends or stop_event."""
        delay = self.app_cfg.reconnect_initial_delay_sec
        host_offset = 0
        offline_strikes = 0

        while not self.stop_event.is_set():
            try:
                danmu_info = await self.api.get_danmu_info(writer.meta.room_id)
            except Exception as exc:  # noqa: BLE001
                LOGGER.warning("getDanmuInfo failed for room %s: %s", writer.meta.room_id, exc)
                if await self._sleep_or_stop(delay):
                    return None
                delay = min(self.app_cfg.reconnect_max_delay_sec, delay * 2.0)
                status, offline_strikes, ended, restart_status = await self._check_stream_alive(
                    writer, session_live_start, offline_strikes
                )
                if ended:
                    return None
                if restart_status is not None:
                    return restart_status
                continue

            outcome, host_offset, offline_strikes, restart_status = await self._connect_and_stream(
                writer,
                danmu_info,
                host_offset,
                session_live_start,
                offline_strikes,
            )

            if outcome == "stopped" or outcome == "ended":
                return None
            if outcome == "new_session":
                return restart_status
            if outcome == "connected_then_dropped":
                delay = self.app_cfg.reconnect_initial_delay_sec

            self.reconnect_count += 1
            LOGGER.info(
                "Room %s disconnected (%s); reconnecting in %.1fs (attempt #%d)",
                writer.meta.room_id,
                outcome,
                delay,
                self.reconnect_count,
            )
            if await self._sleep_or_stop(delay):
                return None
            delay = min(self.app_cfg.reconnect_max_delay_sec, delay * 2.0)

            _st, offline_strikes, ended, restart_status = await self._check_stream_alive(
                writer, session_live_start, offline_strikes
            )
            if ended:
                return None
            if restart_status is not None:
                return restart_status

        return None

    async def _check_stream_alive(
        self,
        writer: XmlSessionWriter,
        session_live_start: datetime,
        offline_strikes: int,
        *,
        preparing_received: bool = False,
    ) -> tuple[RoomStatus | None, int, bool, RoomStatus | None]:
        """Check HTTP live status. Returns (status, offline_strikes, ended, restart_status)."""
        try:
            status = await self.api.get_room_status(writer.meta.room_id, writer.meta.user_name)
        except Exception as exc:  # noqa: BLE001
            LOGGER.warning("Live status check error for room %s: %s", writer.meta.room_id, exc)
            return None, offline_strikes, False, None

        writer.update_metadata(
            room_title=status.title or None,
            area=status.area or None,
            parent_area=status.parent_area or None,
            user_name=status.user_name,
            chapter=status.live_status == 1,
        )

        if status.live_status != 1:
            offline_strikes += 1
            required = 1 if preparing_received else self.app_cfg.offline_grace_checks
            LOGGER.info(
                "Room %s live_status=%d (offline strike %d/%d)",
                writer.meta.room_id,
                status.live_status,
                offline_strikes,
                required,
            )
            if offline_strikes >= required:
                return status, offline_strikes, True, None
            return status, offline_strikes, False, None

        offline_strikes = 0
        if status.live_start_time is not None:
            delta = abs((status.live_start_time - session_live_start).total_seconds())
            if delta > 120.0:
                LOGGER.info(
                    "Room %s live_start_time shifted by %.0fs; starting new XML session",
                    writer.meta.room_id,
                    delta,
                )
                return status, 0, False, status

        return status, 0, False, None

    async def _connect_and_stream(
        self,
        writer: XmlSessionWriter,
        danmu_info: DanmuInfo,
        host_offset: int,
        session_live_start: datetime,
        offline_strikes: int,
    ) -> tuple[str, int, int, RoomStatus | None]:
        """Connect to one WS host, authenticate, and process incoming frames."""
        hosts = danmu_info.hosts
        host = hosts[host_offset % len(hosts)]
        next_host_offset = (host_offset + 1) % len(hosts)
        ws_url = host.wss_url()

        try:
            ws = await self.api.ws_connect(ws_url)
        except Exception as exc:  # noqa: BLE001
            LOGGER.warning("WS connect failed (%s): %s", ws_url, exc)
            return "connect_failed", next_host_offset, offline_strikes, None

        state = {
            "last_rx": time.monotonic(),
            "preparing": False,
            "ended": False,
            "restart_status": None,
            "offline_strikes": offline_strikes,
            "authenticated": False,
        }
        status_wakeup = asyncio.Event()
        close_signal = asyncio.Event()
        self._force_reconnect_event.clear()

        async def _authenticate() -> bool:
            auth_pkt = build_auth_packet(
                writer.meta.room_id,
                danmu_info.token,
                uid=self.api.auth_uid,
                buvid=self.api.buvid3,
            )
            await ws.send_bytes(auth_pkt)
            deadline = time.monotonic() + 10.0
            while time.monotonic() < deadline:
                remaining = max(0.1, deadline - time.monotonic())
                msg = await ws.receive(timeout=remaining)
                if msg.type != aiohttp.WSMsgType.BINARY:
                    if msg.type in (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.CLOSED, aiohttp.WSMsgType.ERROR):
                        return False
                    continue
                state["last_rx"] = time.monotonic()
                for op, obj in unpack_packets(msg.data):
                    if op == OP_AUTH_REPLY:
                        code = obj.get("code") if isinstance(obj, dict) else -1
                        if code == 0:
                            state["authenticated"] = True
                            self.authenticated = True
                            return True
                        LOGGER.warning("WS auth rejected for room %s: %s", writer.meta.room_id, obj)
                        return False
                    if op == OP_SEND_MSG_REPLY and isinstance(obj, dict):
                        self._handle_command(obj, writer, state, status_wakeup)
            LOGGER.warning("WS auth reply timeout for room %s (%s)", writer.meta.room_id, ws_url)
            return False

        async def _receive_loop() -> None:
            try:
                while not ws.closed and not close_signal.is_set():
                    msg = await ws.receive()
                    if msg.type == aiohttp.WSMsgType.BINARY:
                        state["last_rx"] = time.monotonic()
                        for op, obj in unpack_packets(msg.data):
                            if op == OP_HEARTBEAT_REPLY:
                                LOGGER.debug("Room %s popularity=%s", writer.meta.room_id, obj)
                            elif op == OP_SEND_MSG_REPLY and isinstance(obj, dict):
                                self._handle_command(obj, writer, state, status_wakeup)
                    elif msg.type in (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.CLOSED, aiohttp.WSMsgType.ERROR):
                        break
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001
                LOGGER.warning("WS receive error for room %s (%s): %s", writer.meta.room_id, ws_url, exc)
            finally:
                close_signal.set()

        async def _heartbeat_loop() -> None:
            stale_limit = max(75.0, self.app_cfg.heartbeat_interval_sec * 2.5)
            try:
                await ws.send_bytes(build_heartbeat_packet())
                while not ws.closed and not close_signal.is_set() and not self.stop_event.is_set():
                    if await self._sleep_or_stop(self.app_cfg.heartbeat_interval_sec):
                        break
                    if ws.closed or close_signal.is_set():
                        break
                    if (time.monotonic() - state["last_rx"]) > stale_limit:
                        LOGGER.warning(
                            "WS receive stale (>%.0fs) for room %s; reconnecting",
                            stale_limit,
                            writer.meta.room_id,
                        )
                        close_signal.set()
                        break
                    await ws.send_bytes(build_heartbeat_packet())
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001
                LOGGER.warning("WS heartbeat error for room %s: %s", writer.meta.room_id, exc)
                close_signal.set()

        async def _status_loop() -> None:
            while not ws.closed and not close_signal.is_set() and not self.stop_event.is_set():
                interval = 10.0 if state["preparing"] else self.app_cfg.live_check_interval_sec
                status_wakeup.clear()
                _done, pending = await asyncio.wait(
                    [
                        asyncio.create_task(status_wakeup.wait()),
                        asyncio.create_task(self.stop_event.wait()),
                        asyncio.create_task(close_signal.wait()),
                    ],
                    timeout=interval,
                    return_when=asyncio.FIRST_COMPLETED,
                )
                for task in pending:
                    task.cancel()
                await asyncio.gather(*pending, return_exceptions=True)
                if self.stop_event.is_set() or close_signal.is_set() or ws.closed:
                    break

                _st, new_strikes, ended, restart_status = await self._check_stream_alive(
                    writer,
                    session_live_start,
                    int(state["offline_strikes"]),
                    preparing_received=bool(state["preparing"]),
                )
                state["offline_strikes"] = new_strikes
                if ended:
                    state["ended"] = True
                    close_signal.set()
                    break
                if restart_status is not None:
                    state["restart_status"] = restart_status
                    close_signal.set()
                    break
                if _st is not None and _st.live_status == 1:
                    state["preparing"] = False

        async def _control_watch_loop() -> None:
            _done, pending = await asyncio.wait(
                [
                    asyncio.create_task(self.stop_event.wait()),
                    asyncio.create_task(self._force_reconnect_event.wait()),
                    asyncio.create_task(close_signal.wait()),
                ],
                return_when=asyncio.FIRST_COMPLETED,
            )
            for task in pending:
                task.cancel()
            await asyncio.gather(*pending, return_exceptions=True)
            if self._force_reconnect_event.is_set():
                LOGGER.info("Forced reconnect triggered for room %s", writer.meta.room_id)
            close_signal.set()

        recv_task: asyncio.Task[None] | None = None
        bg_tasks: list[asyncio.Task[None]] = []
        try:
            ok = await _authenticate()
            if not ok:
                return "auth_failed", next_host_offset, int(state["offline_strikes"]), None

            LOGGER.info("WS connected and authenticated: room=%s host=%s", writer.meta.room_id, ws_url)
            recv_task = asyncio.create_task(_receive_loop())
            bg_tasks = [
                asyncio.create_task(_heartbeat_loop()),
                asyncio.create_task(_status_loop()),
                asyncio.create_task(_control_watch_loop()),
            ]
            await close_signal.wait()
        except Exception as exc:  # noqa: BLE001
            LOGGER.warning("WS error for room %s (%s): %s", writer.meta.room_id, ws_url, exc)
        finally:
            self.authenticated = False
            all_tasks = ([recv_task] if recv_task is not None else []) + bg_tasks
            for task in all_tasks:
                task.cancel()
            if all_tasks:
                await asyncio.gather(*all_tasks, return_exceptions=True)
            if not ws.closed:
                try:
                    await asyncio.wait_for(ws.close(), timeout=2.0)
                except Exception:  # noqa: BLE001
                    pass

        if self.stop_event.is_set():
            return "stopped", host_offset, int(state["offline_strikes"]), None
        if state["ended"]:
            return "ended", host_offset, int(state["offline_strikes"]), None
        if state["restart_status"] is not None:
            return "new_session", host_offset, 0, state["restart_status"]
        if state["authenticated"]:
            return "connected_then_dropped", next_host_offset, int(state["offline_strikes"]), None
        return "dropped", next_host_offset, int(state["offline_strikes"]), None

    def _handle_command(
        self,
        payload: dict[str, object],
        writer: XmlSessionWriter,
        state: dict[str, object],
        status_wakeup: asyncio.Event,
    ) -> None:
        ev = parse_live_command(
            payload,
            writer.live_start_ms,
            record_sc=self.app_cfg.record_sc,
            record_gifts=self.app_cfg.record_gifts,
            record_guard_as_gift=self.app_cfg.record_guard_as_gift,
        )
        if ev is None:
            return
        if isinstance(ev, (DanmakuEvent, SuperChatEvent, GiftEvent)):
            writer.write_event(ev)
        elif isinstance(ev, RoomChangeEvent):
            writer.update_metadata(room_title=ev.title or None, area=ev.area or None, parent_area=ev.parent_area or None, chapter=True)
        elif isinstance(ev, StreamStateEvent):
            if not ev.is_live:
                LOGGER.info("Received PREPARING event for room %s; scheduling fast offline check", writer.meta.room_id)
                state["preparing"] = True
                status_wakeup.set()
            else:
                state["preparing"] = False
