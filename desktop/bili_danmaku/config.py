"""Configuration and cookie parsing for Bilibili live danmaku recorder."""

from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from pathlib import Path


@dataclass(slots=True)
class RoomConfig:
    """Configuration for a single monitored Bilibili live room."""

    room_id: int
    uid: int | None = None
    alias: str = ""
    enabled: bool = True


@dataclass(slots=True)
class AppConfig:
    """Application-level recorder configuration."""

    rooms: list[RoomConfig] = field(default_factory=list)
    output_dir: Path = field(default_factory=lambda: Path("output"))
    poll_interval_sec: float = 20.0
    live_check_interval_sec: float = 30.0
    offline_grace_checks: int = 2
    heartbeat_interval_sec: float = 30.0
    reconnect_initial_delay_sec: float = 2.0
    reconnect_max_delay_sec: float = 60.0
    record_gifts: bool = True
    record_sc: bool = True
    record_guard_as_gift: bool = True
    cookie: str = ""
    cookie_file: Path = field(default_factory=lambda: Path("cookie.txt"))
    log_level: str = "INFO"
    base_dir: Path = field(default_factory=Path.cwd)

    def load_cookies(self) -> dict[str, str]:
        """Load cookie pairs from inline config.cookie or cookie_file."""
        raw = (self.cookie or "").strip()
        if not raw and self.cookie_file and self.cookie_file.exists():
            lines: list[str] = []
            for line in self.cookie_file.read_text(encoding="utf-8-sig").splitlines():
                stripped = line.strip()
                if not stripped or stripped.startswith("#"):
                    continue
                lines.append(stripped)
            raw = "; ".join(lines)
        return parse_cookie_string(raw)


def parse_cookie_string(raw: str) -> dict[str, str]:
    """Parse a standard Cookie header string into a key-value dict."""
    if not raw:
        return {}
    cleaned = raw.strip()
    cleaned = re.sub(r"^cookie\s*:\s*", "", cleaned, flags=re.IGNORECASE)
    cookies: dict[str, str] = {}
    for part in cleaned.split(";"):
        segment = part.strip()
        if not segment or "=" not in segment:
            continue
        key, value = segment.split("=", 1)
        key = key.strip()
        value = value.strip()
        if key:
            cookies[key] = value
    return cookies


def format_cookie_header(cookies: dict[str, str]) -> str:
    """Format cookie dictionary as an HTTP Cookie header without logging secrets."""
    return "; ".join(f"{k}={v}" for k, v in cookies.items() if k and v is not None)


def _resolve_path(raw_path: str | Path, base_dir: Path) -> Path:
    path = Path(raw_path)
    if path.is_absolute():
        return path
    return (base_dir / path).resolve()


def load_config(config_path: str | Path, output_dir_override: str | Path | None = None) -> AppConfig:
    """Load AppConfig from JSON file, resolving relative paths against config's directory."""
    cfg_file = Path(config_path).resolve()
    base_dir = cfg_file.parent
    data = json.loads(cfg_file.read_text(encoding="utf-8-sig"))

    rooms: list[RoomConfig] = []
    for item in data.get("rooms", []):
        if isinstance(item, int):
            rooms.append(RoomConfig(room_id=item))
            continue
        room_id = int(item["room_id"])
        raw_uid = item.get("uid")
        uid = int(raw_uid) if raw_uid not in (None, "", 0) else None
        rooms.append(
            RoomConfig(
                room_id=room_id,
                uid=uid,
                alias=str(item.get("alias") or "").strip(),
                enabled=bool(item.get("enabled", True)),
            )
        )

    out_dir_raw = output_dir_override if output_dir_override is not None else data.get("output_dir", "output")
    output_dir = _resolve_path(out_dir_raw, base_dir)
    cookie_file_raw = data.get("cookie_file", "cookie.txt")
    cookie_file = _resolve_path(cookie_file_raw, base_dir) if cookie_file_raw else (base_dir / "cookie.txt")

    return AppConfig(
        rooms=rooms,
        output_dir=output_dir,
        poll_interval_sec=max(5.0, float(data.get("poll_interval_sec", 20.0))),
        live_check_interval_sec=max(5.0, float(data.get("live_check_interval_sec", 30.0))),
        offline_grace_checks=max(1, int(data.get("offline_grace_checks", 2))),
        heartbeat_interval_sec=max(10.0, float(data.get("heartbeat_interval_sec", 30.0))),
        reconnect_initial_delay_sec=max(0.5, float(data.get("reconnect_initial_delay_sec", 2.0))),
        reconnect_max_delay_sec=max(5.0, float(data.get("reconnect_max_delay_sec", 60.0))),
        record_gifts=bool(data.get("record_gifts", True)),
        record_sc=bool(data.get("record_sc", True)),
        record_guard_as_gift=bool(data.get("record_guard_as_gift", True)),
        cookie=str(data.get("cookie") or ""),
        cookie_file=cookie_file,
        log_level=str(data.get("log_level", "INFO")).upper(),
        base_dir=base_dir,
    )
