"""CLI entrypoint and multi-room supervisor for Bilibili live danmaku recorder."""

from __future__ import annotations

import argparse
import asyncio
import ctypes
import logging
import os
import signal
import sys
from logging.handlers import RotatingFileHandler
from pathlib import Path

from bili_danmaku.bili_api import BiliApiClient
from bili_danmaku.config import AppConfig, RoomConfig, load_config
from bili_danmaku.room_worker import RoomWorker
from bili_danmaku.xml_writer import make_session_key, recover_orphaned_sessions

LOGGER = logging.getLogger("bili_danmaku")

APP_ROOT = Path(__file__).resolve().parent


def _safe_print(text: str) -> None:
    if sys.stdout is not None:
        try:
            print(text, flush=True)
        except OSError:
            pass


def setup_logging(log_dir: Path, level_name: str) -> None:
    log_dir.mkdir(parents=True, exist_ok=True)
    log_file = log_dir / "recorder.log"
    level = getattr(logging, level_name.upper(), logging.INFO)

    root_logger = logging.getLogger()
    root_logger.setLevel(level)
    root_logger.handlers.clear()

    fmt = logging.Formatter(
        fmt="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
        datefmt="%Y-%m-%d %H:%M:%S",
    )
    file_handler = RotatingFileHandler(
        log_file,
        maxBytes=5 * 1024 * 1024,
        backupCount=3,
        encoding="utf-8",
    )
    file_handler.setFormatter(fmt)
    root_logger.addHandler(file_handler)

    if sys.stdout is not None:
        console = logging.StreamHandler(sys.stdout)
        console.setFormatter(fmt)
        root_logger.addHandler(console)


def is_pid_running(pid: int) -> bool:
    """Check whether a process ID is alive on Windows (or POSIX fallback)."""
    if pid <= 0:
        return False
    if os.name == "nt":
        PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
        STILL_ACTIVE = 259
        kernel32 = ctypes.windll.kernel32
        handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, int(pid))
        if not handle:
            err = ctypes.GetLastError()
            return err == 5  # ERROR_ACCESS_DENIED means process exists
        try:
            exit_code = ctypes.c_ulong(0)
            if kernel32.GetExitCodeProcess(handle, ctypes.byref(exit_code)):
                return exit_code.value == STILL_ACTIVE
            return False
        finally:
            kernel32.CloseHandle(handle)
    try:
        os.kill(pid, 0)
        return True
    except OSError:
        return False


def acquire_pid_lock(pid_file: Path) -> bool:
    """Create PID lockfile if no live instance holds it."""
    pid_file.parent.mkdir(parents=True, exist_ok=True)
    if pid_file.exists():
        raw = pid_file.read_text(encoding="utf-8", errors="ignore").strip()
        if raw.isdigit():
            existing_pid = int(raw)
            if existing_pid != os.getpid() and is_pid_running(existing_pid):
                return False
        try:
            pid_file.unlink()
        except OSError:
            pass
    tmp = pid_file.with_suffix(".pid.tmp")
    tmp.write_text(str(os.getpid()), encoding="utf-8")
    os.replace(tmp, pid_file)
    return True


def release_pid_lock(pid_file: Path) -> None:
    try:
        if pid_file.exists() and pid_file.read_text(encoding="utf-8", errors="ignore").strip() == str(os.getpid()):
            pid_file.unlink()
    except OSError:
        pass


async def _batch_poller_loop(
    workers: list[RoomWorker],
    api: BiliApiClient,
    poll_interval: float,
    stop_event: asyncio.Event,
) -> None:
    """Batch poll live status for all currently offline rooms with known UIDs."""
    while not stop_event.is_set():
        try:
            await asyncio.wait_for(stop_event.wait(), timeout=poll_interval)
            break
        except asyncio.TimeoutError:
            pass

        offline_by_uid = {
            w.uid: w for w in workers if w.room_cfg.enabled and not w.is_recording and w.uid
        }
        if offline_by_uid:
            try:
                statuses = await api.get_status_by_uids(list(offline_by_uid.keys()))
                for uid, worker in offline_by_uid.items():
                    if uid in statuses:
                        worker.notify_status(statuses[uid])
            except Exception as exc:  # noqa: BLE001
                LOGGER.warning("Batch status poll failed: %s", exc)


async def _stop_signal_watcher(stop_signal_file: Path, stop_event: asyncio.Event) -> None:
    """Poll for logs/stop.signal so Windows scripts can trigger graceful XML finalization."""
    while not stop_event.is_set():
        if stop_signal_file.exists():
            LOGGER.info("Detected stop signal file %s; shutting down gracefully", stop_signal_file)
            try:
                stop_signal_file.unlink()
            except OSError:
                pass
            stop_event.set()
            return
        await asyncio.sleep(0.5)


async def run_recorder(
    cfg: AppConfig,
    log_dir: Path,
    *,
    once_room: int | None = None,
    duration_sec: float | None = None,
) -> int:
    stop_event = asyncio.Event()
    stop_signal_file = log_dir / "stop.signal"
    if stop_signal_file.exists():
        try:
            stop_signal_file.unlink()
        except OSError:
            pass

    loop = asyncio.get_running_loop()

    def _on_signal(signum: int, _frame: object) -> None:
        LOGGER.info("Received signal %s; shutting down gracefully", signum)
        loop.call_soon_threadsafe(stop_event.set)

    for sig_name in ("SIGINT", "SIGTERM", "SIGBREAK"):
        sig = getattr(signal, sig_name, None)
        if sig is not None:
            try:
                signal.signal(sig, _on_signal)
            except (ValueError, RuntimeError):
                pass

    cookies = cfg.load_cookies()
    if cookies.get("SESSDATA"):
        LOGGER.info("Loaded user cookie configuration (cookie keys=%d)", len(cookies))
    else:
        LOGGER.info("Running in cookie-free anonymous mode (auto buvid3 + WBI)")

    target_rooms = (
        [RoomConfig(room_id=once_room, enabled=True)]
        if once_room is not None
        else [r for r in cfg.rooms if r.enabled]
    )
    if not target_rooms:
        LOGGER.warning("No enabled rooms configured in config.json")
        return 0

    async with BiliApiClient(cookies=cookies) as api:
        try:
            await api.ensure_wbi()
        except Exception as exc:  # noqa: BLE001
            LOGGER.warning("Initial WBI/buvid3 warmup failed (will retry on demand): %s", exc)

        workers = [
            RoomWorker(
                room_cfg,
                cfg,
                api,
                stop_event,
                use_batch_poller=(once_room is None),
            )
            for room_cfg in target_rooms
        ]

        await asyncio.gather(*(w.resolve_identity() for w in workers))

        # Check currently live rooms so orphan recovery skips any actively live broadcast session.
        active_keys: set[str] = set()
        uids = [w.uid for w in workers if w.uid]
        if uids:
            try:
                initial_statuses = await api.get_status_by_uids(uids)
                for w in workers:
                    if w.uid and w.uid in initial_statuses:
                        st = initial_statuses[w.uid]
                        w.notify_status(st)
                        if st.live_status == 1 and st.live_start_time is not None:
                            active_keys.add(make_session_key(st.room_id or w.real_room_id, st.live_start_time))
            except Exception as exc:  # noqa: BLE001
                LOGGER.warning("Initial batch status check failed: %s", exc)

        recovered = recover_orphaned_sessions(cfg.output_dir, active_session_keys=active_keys)
        if recovered:
            LOGGER.info("Recovered %d orphaned XML session(s)", len(recovered))

        tasks: list[asyncio.Task[None]] = [asyncio.create_task(w.run()) for w in workers]
        tasks.append(asyncio.create_task(_stop_signal_watcher(stop_signal_file, stop_event)))
        if once_room is None:
            tasks.append(asyncio.create_task(_batch_poller_loop(workers, api, cfg.poll_interval_sec, stop_event)))

        if duration_sec is not None and duration_sec > 0:
            async def _auto_stop() -> None:
                try:
                    await asyncio.wait_for(stop_event.wait(), timeout=duration_sec)
                except asyncio.TimeoutError:
                    LOGGER.info("Configured duration %.1fs reached; stopping", duration_sec)
                    stop_event.set()

            tasks.append(asyncio.create_task(_auto_stop()))

        try:
            await stop_event.wait()
            done, pending = await asyncio.wait(tasks, timeout=8.0)
            for task in pending:
                task.cancel()
            if pending:
                await asyncio.gather(*pending, return_exceptions=True)
            for task in done:
                if not task.cancelled() and task.exception() is not None:
                    LOGGER.error("Worker task exited with error: %s", task.exception())
        except asyncio.CancelledError:
            stop_event.set()
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)

    LOGGER.info("Recorder stopped cleanly")
    return 0


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Lightweight Bilibili live danmaku XML recorder")
    parser.add_argument("--config", type=Path, default=APP_ROOT / "config.json", help="Path to config.json")
    parser.add_argument("--once-room", type=int, default=None, help="Monitor/record a single room ID")
    parser.add_argument("--duration", type=float, default=None, help="Auto-stop after N seconds")
    parser.add_argument("--output-dir", type=Path, default=None, help="Override XML output directory")
    parser.add_argument("--no-pid", action="store_true", help="Do not create logs/recorder.pid lockfile")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    cfg = load_config(args.config, output_dir_override=args.output_dir)
    log_dir = APP_ROOT / "logs"
    setup_logging(log_dir, cfg.log_level)

    pid_file = log_dir / "recorder.pid"
    if not args.no_pid:
        if not acquire_pid_lock(pid_file):
            msg = f"Another recorder instance is already running (PID file: {pid_file})"
            LOGGER.error(msg)
            _safe_print(msg)
            return 1

    try:
        return asyncio.run(
            run_recorder(
                cfg,
                log_dir,
                once_room=args.once_room,
                duration_sec=args.duration,
            )
        )
    finally:
        if not args.no_pid:
            release_pid_lock(pid_file)


if __name__ == "__main__":
    raise SystemExit(main())
