"""Bilibili live WebSocket binary protocol encoder and decoder."""

from __future__ import annotations

import json
import logging
import struct
import zlib
from typing import Any

import brotli

LOGGER = logging.getLogger(__name__)

HEADER_STRUCT = struct.Struct(">IHHII")

OP_HEARTBEAT = 2
OP_HEARTBEAT_REPLY = 3
OP_SEND_MSG_REPLY = 5
OP_AUTH = 7
OP_AUTH_REPLY = 8

PROTO_JSON = 0
PROTO_INT = 1
PROTO_ZLIB = 2
PROTO_BROTLI = 3


def pack_packet(body: bytes, op: int, protover: int = 1, seq: int = 1) -> bytes:
    """Pack a 16-byte Bilibili WebSocket binary frame."""
    header_len = HEADER_STRUCT.size
    packet_len = header_len + len(body)
    return HEADER_STRUCT.pack(packet_len, header_len, protover, op, seq) + body


def build_auth_packet(room_id: int, token: str, uid: int = 0, buvid: str = "") -> bytes:
    """Build OP_AUTH (7) handshake frame requesting protover=3 (Brotli)."""
    payload: dict[str, Any] = {
        "uid": int(uid),
        "roomid": int(room_id),
        "protover": PROTO_BROTLI,
        "platform": "web",
        "type": 2,
        "key": token,
    }
    if buvid:
        payload["buvid"] = buvid
    body = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    return pack_packet(body, OP_AUTH, protover=PROTO_INT, seq=1)


def build_heartbeat_packet() -> bytes:
    """Build OP_HEARTBEAT (2) keepalive frame."""
    return pack_packet(b"[object Object]", OP_HEARTBEAT, protover=PROTO_INT, seq=1)


def unpack_packets(data: bytes) -> list[tuple[int, Any]]:
    """Decode one or more concatenated/compressed Bilibili binary frames."""
    packets: list[tuple[int, Any]] = []
    offset = 0
    total_len = len(data)

    while offset + HEADER_STRUCT.size <= total_len:
        packet_len, header_len, protover, op, _seq = HEADER_STRUCT.unpack_from(data, offset)
        if packet_len < header_len or header_len < HEADER_STRUCT.size or offset + packet_len > total_len:
            LOGGER.warning(
                "Malformed frame header: offset=%d packet_len=%d header_len=%d total=%d",
                offset,
                packet_len,
                header_len,
                total_len,
            )
            break

        body = data[offset + header_len : offset + packet_len]
        offset += packet_len

        if op == OP_AUTH_REPLY:
            try:
                packets.append((OP_AUTH_REPLY, json.loads(body.decode("utf-8", errors="replace"))))
            except json.JSONDecodeError as exc:
                LOGGER.warning("Failed to decode OP_AUTH_REPLY JSON: %s", exc)
        elif op == OP_HEARTBEAT_REPLY:
            popularity = struct.unpack(">I", body[:4])[0] if len(body) >= 4 else 0
            packets.append((OP_HEARTBEAT_REPLY, popularity))
        elif op == OP_SEND_MSG_REPLY:
            if protover == PROTO_JSON:
                try:
                    packets.append((OP_SEND_MSG_REPLY, json.loads(body.decode("utf-8", errors="replace"))))
                except json.JSONDecodeError as exc:
                    LOGGER.warning("Failed to decode JSON danmaku payload: %s", exc)
            elif protover == PROTO_ZLIB:
                try:
                    decompressed = zlib.decompress(body)
                except zlib.error as exc:
                    LOGGER.warning("zlib decompression failed: %s", exc)
                    continue
                packets.extend(unpack_packets(decompressed))
            elif protover == PROTO_BROTLI:
                try:
                    decompressed = brotli.decompress(body)
                except brotli.error as exc:
                    LOGGER.warning("brotli decompression failed: %s", exc)
                    continue
                packets.extend(unpack_packets(decompressed))
            else:
                # Attempt JSON fallback for unknown plain protover
                try:
                    packets.append((OP_SEND_MSG_REPLY, json.loads(body.decode("utf-8", errors="replace"))))
                except json.JSONDecodeError:
                    LOGGER.debug("Ignoring OP_SEND_MSG_REPLY with protover=%d", protover)
        else:
            LOGGER.debug("Ignoring frame with op=%d protover=%d", op, protover)

    return packets
