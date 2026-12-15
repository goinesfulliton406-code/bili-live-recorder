"""Live end-to-end smoke test against an active public Bilibili live room."""

from __future__ import annotations

import argparse
import asyncio
import json
import sys
import time
from pathlib import Path

APP_ROOT = Path(__file__).resolve().parent.parent
if str(APP_ROOT) not in sys.path:
    sys.path.insert(0, str(APP_ROOT))

from bili_danmaku.bili_api import BiliApiClient  # noqa: E402
from bili_danmaku.config import AppConfig, RoomConfig  # noqa: E402
from bili_danmaku.room_worker import RoomWorker  # noqa: E402
from tests.test_unit import validate_xml_compatible_with_burn_danmaku  # noqa: E402


async def run_smoke(room_id: int | None, duration_sec: float, out_dir: Path) -> int:
    stop_event = asyncio.Event()
    cfg = AppConfig(
        output_dir=out_dir,
        poll_interval_sec=5.0,
        live_check_interval_sec=15.0,
        offline_grace_checks=2,
        heartbeat_interval_sec=15.0,
        reconnect_initial_delay_sec=1.5,
        reconnect_max_delay_sec=10.0,
        record_gifts=True,
        record_sc=True,
        record_guard_as_gift=True,
        base_dir=APP_ROOT,
    )

    async with BiliApiClient(cookies={}) as api:
        await api.ensure_wbi()
        chosen_room_id = room_id
        if chosen_room_id is None:
            candidates = await api.get_popular_live_rooms(limit=10)
            for item in candidates:
                rid = int(item.get("roomid") or 0)
                if not rid:
                    continue
                st = await api.get_room_status(rid, str(item.get("uname") or ""))
                if st.live_status == 1:
                    chosen_room_id = st.room_id
                    break
        if not chosen_room_id:
            raise RuntimeError("No live public Bilibili room found for smoke test")

        status = await api.get_room_status(chosen_room_id)
        if status.live_status != 1:
            raise RuntimeError(f"Chosen room {chosen_room_id} is not live (live_status={status.live_status})")

        print(
            f"[smoke] Target room={status.room_id} anchor={status.user_name} "
            f"title={status.title!r} area={status.parent_area}/{status.area}",
            flush=True,
        )

        worker = RoomWorker(
            RoomConfig(room_id=status.room_id, uid=status.uid, alias=status.user_name, enabled=True),
            cfg,
            api,
            stop_event,
            use_batch_poller=False,
        )
        task = asyncio.create_task(worker.run())

        start_mono = time.monotonic()
        reconnected = False
        while (time.monotonic() - start_mono) < duration_sec:
            await asyncio.sleep(1.0)
            elapsed = time.monotonic() - start_mono
            writer = worker._active_writer
            if not reconnected and elapsed >= min(12.0, duration_sec * 0.4):
                if writer is not None and sum(writer.meta.counts.values()) >= 1:
                    print(f"[smoke] Triggering simulated WS disconnect at {elapsed:.1f}s...", flush=True)
                    worker.force_reconnect()
                    reconnected = True
                elif elapsed >= duration_sec * 0.5:
                    print(f"[smoke] Triggering simulated WS disconnect at {elapsed:.1f}s...", flush=True)
                    worker.force_reconnect()
                    reconnected = True

        # Wait a tiny extra grace window if zero emotes have arrived yet and <45s total
        writer = worker._active_writer
        if writer is not None and writer.meta.counts.get("d", 0) > 0 and duration_sec < 45.0:
            part_text = writer.events_part_path.read_text(encoding="utf-8", errors="ignore")
            if "[https://" not in part_text:
                extra_deadline = time.monotonic() + 10.0
                while time.monotonic() < extra_deadline:
                    await asyncio.sleep(1.0)
                    part_text = writer.events_part_path.read_text(encoding="utf-8", errors="ignore")
                    if "[https://" in part_text:
                        break

        stop_event.set()
        await asyncio.wait_for(task, timeout=12.0)

    xml_path = worker.last_finalized_path
    if xml_path is None or not xml_path.exists():
        raise RuntimeError("No finalized XML produced by smoke test")

    stats = validate_xml_compatible_with_burn_danmaku(xml_path)
    lines = xml_path.read_text(encoding="utf-8").splitlines()
    d_samples = [ln.strip() for ln in lines if ln.lstrip().startswith("<d ")][:3]
    emote_samples = [ln.strip() for ln in lines if "[https://" in ln][:2]
    sc_samples = [ln.strip() for ln in lines if ln.lstrip().startswith("<sc ")][:2]
    gift_samples = [ln.strip() for ln in lines if ln.lstrip().startswith("<gift ")][:2]

    summary = {
        "room_id": status.room_id,
        "anchor": status.user_name,
        "title": status.title,
        "xml_file": str(xml_path),
        "elapsed_sec": round(time.monotonic() - start_mono, 2),
        "reconnect_count": worker.reconnect_count,
        "counts": stats,
        "burn_danmaku_compat_passed": True,
        "d_samples": d_samples,
        "emote_samples": emote_samples,
        "sc_samples": sc_samples,
        "gift_samples": gift_samples,
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2), flush=True)
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Live Bilibili danmaku recorder smoke test")
    parser.add_argument("--room-id", type=int, default=None, help="Explicit live room ID")
    parser.add_argument("--duration", type=float, default=35.0, help="Recording duration in seconds")
    parser.add_argument("--output-dir", type=Path, default=APP_ROOT / "output_smoke_test")
    args = parser.parse_args()
    return asyncio.run(run_smoke(args.room_id, args.duration, args.output_dir))


if __name__ == "__main__":
    raise SystemExit(main())
