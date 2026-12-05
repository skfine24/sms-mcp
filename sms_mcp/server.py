"""SMS MCP server: read, send, forward and inspect SMS/MMS on a USB-connected Android phone."""

from __future__ import annotations

import json
from datetime import datetime
from pathlib import Path
from typing import Any

from mcp.server.fastmcp import FastMCP

from .bridge import Bridge, BridgeError, REMOTE_IN

mcp = FastMCP("sms")

_bridge: Bridge | None = None
PHOTO_DIR = Path(__file__).resolve().parent.parent / "photos"


def get_bridge(refresh: bool = False) -> Bridge:
    global _bridge
    if _bridge is None or refresh:
        _bridge = Bridge()
    return _bridge


def _call(method: str, req: dict | None = None, timeout: int = 120) -> dict:
    try:
        return get_bridge().call(method, req, timeout)
    except BridgeError as exc:
        # A stale serial (phone re-plugged) is the most common failure: retry once.
        if "not connected" in str(exc) or "not found" in str(exc):
            return get_bridge(refresh=True).call(method, req, timeout)
        raise


def _json(obj: Any) -> str:
    return json.dumps(obj, ensure_ascii=False, indent=2)


def _iso(ms: int | None) -> str | None:
    if not ms:
        return None
    return datetime.fromtimestamp(ms / 1000).strftime("%Y-%m-%d %H:%M:%S")


def _decode_mms_text(value: str | None) -> str | None:
    """MMS subject/text columns hold raw UTF-8 bytes surfaced as Latin-1 text."""
    if not value:
        return value
    try:
        return value.encode("latin-1").decode("utf-8")
    except (UnicodeEncodeError, UnicodeDecodeError):
        return value


def _message_view(m: dict) -> dict:
    return {
        "id": m.get("id"),
        "thread_id": m.get("thread_id"),
        "address": m.get("address"),
        "name": m.get("name"),
        "direction": "sent" if m.get("type") == 2 else "inbox",
        "date": _iso(m.get("date")),
        "date_ms": m.get("date"),
        "read": bool(m.get("read")),
        "body": m.get("body"),
    }


def _thread_view(t: dict) -> dict:
    return {
        "thread_id": t.get("thread_id"),
        "address": t.get("address"),
        "name": t.get("name"),
        "last_date": _iso(t.get("date")),
        "last_message": t.get("body"),
        "direction": "sent" if t.get("type") == 2 else "inbox",
        "count": t.get("count"),
        "unread": t.get("unread"),
    }


def _call_view(c: dict) -> dict:
    return {
        "id": c.get("id"),
        "number": c.get("number"),
        "name": c.get("name"),
        "date": _iso(c.get("date")),
        "date_ms": c.get("date"),
        "duration": c.get("duration"),
        "type": c.get("type"),
        "type_label": c.get("type_label"),
        "read": bool(c.get("read")),
    }


# ---------------------------------------------------------------- status

@mcp.tool()
def sms_status() -> str:
    """휴대폰 연결 상태, 브릿지 앱, 권한, 메시지 개수를 확인합니다."""
    info = _call("ping")
    counts = dict(info.get("counts") or {})
    counts.setdefault("missed_calls", 0)
    return _json(
        {
            "connected": True,
            "device": f"{info.get('manufacturer')} {info.get('model')}",
            "android": info.get("android"),
            "sdk": info.get("sdk"),
            "default_sms_app": info.get("default_sms_package"),
            "subscription_id": info.get("sub_id"),
            "counts": counts,
        }
    )


# ---------------------------------------------------------------- reading

@mcp.tool()
def sms_threads(limit: int = 20) -> str:
    """대화 목록(스레드)을 최근 순으로 조회합니다. 각 항목에 마지막 문자와 안읽음 수가 포함됩니다."""
    data = _call("threads", {"limit": limit})
    return _json(
        {
            "count": data.get("count"),
            "threads": [_thread_view(t) for t in data.get("threads", [])],
        }
    )


@mcp.tool()
def sms_list_messages(
    folder: str = "inbox",
    address: str | None = None,
    thread_id: int | None = None,
    since_ms: int | None = None,
    until_ms: int | None = None,
    limit: int = 20,
    offset: int = 0,
) -> str:
    """문자 목록을 조회합니다.

    folder: inbox(받은편지함) / sent(보낸편지함) / all(전체)
    address: 전화번호 일부로 필터 (예: "0101234")
    thread_id: 특정 대화만 조회
    since_ms / until_ms: epoch 밀리초 범위 필터
    """
    req: dict[str, Any] = {"folder": folder, "limit": limit, "offset": offset}
    if address:
        req["address"] = address
    if thread_id is not None:
        req["thread_id"] = thread_id
    if since_ms is not None:
        req["since"] = since_ms
    if until_ms is not None:
        req["until"] = until_ms

    data = _call("messages", req)
    return _json(
        {
            "folder": data.get("folder"),
            "count": data.get("count"),
            "messages": [_message_view(m) for m in data.get("messages", [])],
        }
    )


@mcp.tool()
def sms_read(
    message_id: int | None = None,
    address: str | None = None,
    limit: int = 1,
    mark_read: bool = False,
) -> str:
    """문자 한 건 또는 특정 번호의 최근 문자를 읽습니다.

    message_id가 있으면 그 문자를, 없으면 address의 최근 문자 limit건을 읽습니다.
    mark_read=True 이면 읽음 처리합니다.
    """
    if message_id is not None:
        data = _call("message", {"id": message_id})
        msg = data.get("message")
        if not msg or not msg.get("found"):
            return _json({"found": False, "message_id": message_id})
        if mark_read:
            _call("mark_read", {"id": message_id})
        return _json({"found": True, "message": _message_view(msg)})

    if not address:
        raise ValueError("message_id 또는 address 중 하나가 필요합니다")

    data = _call("messages", {"folder": "inbox", "address": address, "limit": limit})
    messages = [_message_view(m) for m in data.get("messages", [])]
    if mark_read and messages:
        _call("mark_read", {"address": address})
    return _json({"count": len(messages), "messages": messages})


@mcp.tool()
def sms_search(query: str, folder: str = "all", limit: int = 20) -> str:
    """문자 본문이나 발신번호에서 query 문자열을 검색합니다."""
    data = _call("search", {"query": query, "folder": folder, "limit": limit})
    return _json(
        {
            "query": data.get("query"),
            "count": data.get("count"),
            "messages": [_message_view(m) for m in data.get("messages", [])],
        }
    )


@mcp.tool()
def sms_contact(number: str) -> str:
    """전화번호로 연락처 이름을 조회합니다."""
    data = _call("contact", {"number": number})
    return _json({"number": data.get("number"), "name": data.get("name")})


@mcp.tool()
def sms_calls(
    kind: str = "all",
    limit: int = 20,
    offset: int = 0,
    since_ms: int | None = None,
    until_ms: int | None = None,
) -> str:
    """통화 기록을 조회합니다.

    kind: all(전체) / missed(부재중) / incoming(수신) / outgoing(발신) /
          voicemail / rejected / blocked / answered_externally
    since_ms / until_ms: epoch 밀리초 범위 필터
    duration: 통화 시간(초), read: 확인 여부
    """
    req: dict[str, Any] = {"kind": kind, "limit": limit, "offset": offset}
    if since_ms is not None:
        req["since"] = since_ms
    if until_ms is not None:
        req["until"] = until_ms

    data = _call("calls", req)
    return _json(
        {
            "kind": data.get("kind"),
            "count": data.get("count"),
            "calls": [_call_view(c) for c in data.get("calls", [])],
        }
    )


# ---------------------------------------------------------------- sending

@mcp.tool()
def sms_send(address: str, body: str, wait: bool = True, timeout: int = 60) -> str:
    """SMS를 발송합니다(장문은 자동 분할). 발송 결과를 확인합니다.

    address: 수신 번호 (예: "01012345678")
    body: 본문
    wait: True면 실제 발송 결과 브로드캐스트를 기다립니다
    """
    bridge = get_bridge()
    data = bridge.call("send_sms", {"address": address, "body": body})
    token = data["token"]
    parts = int(data.get("parts", 1))
    events = bridge.wait_result(token, parts, timeout) if wait else []
    ok = bool(events) and all(e.get("ok") for e in events)
    return _json(
        {
            "sent": ok if wait else None,
            "queued": True,
            "address": address,
            "parts": parts,
            "events": events,
        }
    )


@mcp.tool()
def sms_forward(
    message_id: int,
    address: str,
    note: str = "",
    wait: bool = True,
    timeout: int = 60,
) -> str:
    """받은 문자를 다른 번호로 전달합니다. note가 있으면 본문 앞에 붙습니다."""
    bridge = get_bridge()
    data = bridge.call("message", {"id": message_id})
    msg = data.get("message")
    if not msg or not msg.get("found"):
        raise ValueError(f"message {message_id} not found")
    body = msg.get("body") or ""
    if note:
        body = f"{note}\n{body}"

    sent = bridge.call("send_sms", {"address": address, "body": body})
    token = sent["token"]
    parts = int(sent.get("parts", 1))
    events = bridge.wait_result(token, parts, timeout) if wait else []
    ok = bool(events) and all(e.get("ok") for e in events)
    return _json(
        {
            "sent": ok if wait else None,
            "address": address,
            "source_message_id": message_id,
            "body": body,
            "parts": parts,
            "events": events,
        }
    )


@mcp.tool()
def sms_send_photo(
    address: str,
    images: list[str],
    body: str = "",
    subject: str = "",
    wait: bool = True,
    timeout: int = 180,
) -> str:
    """사진을 MMS로 발송합니다. images는 이 PC의 이미지 파일 경로 목록입니다."""
    if not images:
        raise ValueError("images 가 비어 있습니다")

    bridge = get_bridge()
    remotes = [bridge.push(path) for path in images]
    data = bridge.call("send_mms", {"address": address, "body": body, "subject": subject, "images": remotes})
    token = data["token"]
    events = bridge.wait_result(token, 1, timeout) if wait else []
    ok = any(e.get("ok") for e in events)
    return _json(
        {
            "sent": ok if wait else None,
            "address": address,
            "pdu_bytes": data.get("pdu_bytes"),
            "parts": data.get("parts"),
            "events": events,
        }
    )


# ---------------------------------------------------------------- MMS / photos

@mcp.tool()
def sms_list_mms(limit: int = 20, box: int | None = None) -> str:
    """MMS(사진 문자) 목록을 조회합니다. box=1 받은편지함, box=2 보낸편지함."""
    req: dict[str, Any] = {"limit": limit}
    if box is not None:
        req["box"] = box
    data = _call("mms_list", req)
    messages = []
    for m in data.get("messages", []):
        messages.append(
            {
                "id": m.get("id"),
                "address": m.get("address"),
                "subject": _decode_mms_text(m.get("subject")),
                "date": _iso(m.get("date")),
                "date_ms": m.get("date"),
                "read": bool(m.get("read")),
                "box": m.get("msg_box"),
            }
        )
    return _json({"count": len(messages), "messages": messages})


@mcp.tool()
def sms_attachments(mms_id: int) -> str:
    """MMS 한 건의 첨부(사진/텍스트) 목록을 조회합니다. path는 휴대폰 내부 경로입니다."""
    data = _call("attachments", {"mms_id": mms_id})
    attachments = []
    for att in data.get("attachments", []):
        item = dict(att)
        if item.get("text"):
            item["text"] = _decode_mms_text(item["text"])
        attachments.append(item)
    return _json(
        {
            "mms_id": mms_id,
            "count": data.get("count"),
            "attachments": attachments,
        }
    )


@mcp.tool()
def sms_save_photo(
    mms_id: int,
    part_id: int | None = None,
    out_dir: str | None = None,
) -> str:
    """MMS 첨부 사진을 이 PC로 저장하고 로컬 경로를 반환합니다.

    part_id를 지정하지 않으면 이미지 첨부를 모두 저장합니다.
    out_dir 기본값: 저장소의 photos 폴더
    """
    bridge = get_bridge()
    data = bridge.call("attachments", {"mms_id": mms_id})

    target = Path(out_dir) if out_dir else PHOTO_DIR
    target.mkdir(parents=True, exist_ok=True)

    saved = []
    for att in data.get("attachments", []):
        remote = att.get("path")
        if not remote:
            continue
        if part_id is not None and att.get("part_id") != part_id:
            continue
        ct = att.get("content_type") or ""
        if not (ct.startswith("image/") or ct.startswith("video/")):
            continue
        name = Path(remote).name
        local = bridge.pull(remote, target / f"mms{mms_id}_{name}")
        saved.append(
            {
                "part_id": att.get("part_id"),
                "content_type": ct,
                "size": att.get("size"),
                "local_path": str(local),
            }
        )

    return _json({"mms_id": mms_id, "saved": saved, "count": len(saved)})


def main() -> None:
    mcp.run()


if __name__ == "__main__":
    main()
