"""Importer & sync bridge for local AntiGem conversations and transcripts."""

from __future__ import annotations

import datetime
import json
import os
import re
import sqlite3
from pathlib import Path
from typing import Any


DEFAULT_ANTIGEM_DIR = Path(os.environ.get("ANTIGEM_DATA_DIR") or (Path.home() / ".gemini" / "antigravity-cli"))


def _iso_to_epoch(ts: str, fallback: float = 0.0) -> float:
    raw = (ts or "").strip()
    if not raw:
        return fallback
    # Normalize space separator and >6 fractional digits from Go/Rust RFC3339Nano
    cleaned = raw.replace(" ", "T")
    if cleaned.endswith("Z"):
        cleaned = cleaned[:-1] + "+00:00"
    cleaned = re.sub(r"\.(\d{6})\d+", r".\1", cleaned)
    try:
        return datetime.datetime.fromisoformat(cleaned).timestamp()
    except Exception:
        return fallback


def _extract_project_name(workspace_uris_json: str) -> str:
    raw = (workspace_uris_json or "").strip()
    if not raw:
        return "jarvis-core"
    try:
        arr = json.loads(raw)
        if isinstance(arr, list) and arr:
            last = str(arr[-1]).rstrip("/")
            name = last.split("/")[-1]
            if name:
                return name
    except Exception:
        pass
    return "jarvis-core"


def _normalize_model_name(raw_model: str) -> tuple[str, str]:
    m = (raw_model or "").strip()
    if not m:
        return ("antigravity", "gemini-4-hydrogen-xhigh")
    low = m.lower()
    if "claude" in low or "opus" in low or "sonnet" in low:
        return ("claude", m)
    if "gemini" in low or "hydrogen" in low or "helium" in low:
        return ("antigravity", m)
    return ("antigravity", m)


def clean_antigem_user_text(raw: str, media: list[dict[str, Any]] | None = None) -> str:
    text = raw or ""
    m_req = re.search(r"<USER_REQUEST>(.*?)</USER_REQUEST>", text, flags=re.S)
    if m_req:
        text = m_req.group(1)
    text = re.sub(r"<antigem-expansion[^>]*>.*?</antigem-expansion>", "", text, flags=re.S)
    text = re.sub(r"<ADDITIONAL_METADATA>.*?</ADDITIONAL_METADATA>", "", text, flags=re.S)
    text = re.sub(r"<voice_instructions>.*?</voice_instructions>", "", text, flags=re.S)

    talker_parts: list[str] = []
    m_talk = re.search(r"<talker_agent_context>(.*?)</talker_agent_context>", text, flags=re.S)
    if m_talk:
        for line in m_talk.group(1).splitlines():
            mu = re.search(r'\buser:\s*"(.*)"', line)
            if mu:
                talker_parts.append(mu.group(1).strip())
        text = re.sub(r"<talker_agent_context>.*?</talker_agent_context>", "", text, flags=re.S)

    cleaned = text.strip()
    if not cleaned and talker_parts:
        cleaned = " ".join(p for p in talker_parts if p)

    media_notes: list[str] = []
    for item in media or []:
        if not isinstance(item, dict):
            continue
        mime = str(item.get("mime_type", ""))
        uri = str(item.get("uri", ""))
        fname = Path(uri).name if uri else ""
        if mime.startswith("image/"):
            media_notes.append(f"[Image: {fname}]" if fname else "[Image attached]")
        elif mime.startswith("audio/"):
            media_notes.append(f"[Voice note: {fname}]" if fname else "[Voice note]")
        elif mime.startswith("video/"):
            media_notes.append(f"[Video: {fname}]" if fname else "[Video attached]")
        elif fname:
            media_notes.append(f"[File: {fname}]")

    if media_notes:
        tag_str = " ".join(media_notes)
        if not cleaned or cleaned.lower() in ("voice note", "image", "audio", "video"):
            cleaned = tag_str
        else:
            cleaned = f"{cleaned}\n{tag_str}"
    return cleaned.strip()


def list_antigem_sessions(data_dir: Path | str | None = None, limit: int = 30) -> list[dict[str, Any]]:
    base = Path(data_dir) if data_dir else DEFAULT_ANTIGEM_DIR
    brain_dir = base / "brain"
    summ_db = base / "conversation_summaries.db"
    sessions: list[dict[str, Any]] = []
    seen: set[str] = set()

    if summ_db.is_file():
        try:
            conn = sqlite3.connect(f"file:{summ_db}?mode=ro", uri=True)
            rows = conn.execute(
                "SELECT conversation_id, title, preview, step_count, last_modified_time, workspace_uris "
                "FROM conversation_summaries ORDER BY last_modified_time DESC LIMIT ?",
                (max(1, min(100, limit * 2)),),
            ).fetchall()
            conn.close()
            for cid, title, preview, step_count, mtime, ws_json in rows:
                cid_s = str(cid or "").strip()
                if not cid_s or cid_s in seen:
                    continue
                t_path = brain_dir / cid_s / ".system_generated" / "logs" / "transcript.jsonl"
                if not t_path.is_file():
                    continue
                seen.add(cid_s)
                clean_title = (title or preview or "").strip()
                if not clean_title:
                    clean_title = f"AntiGem Chat {cid_s[:8]}"
                if len(clean_title) > 76:
                    clean_title = clean_title[:73].rstrip() + "..."
                sessions.append({
                    "id": cid_s,
                    "thread_id": f"ag-{cid_s}",
                    "title": clean_title,
                    "project_name": _extract_project_name(str(ws_json or "")),
                    "step_count": int(step_count or 0),
                    "updated_at": _iso_to_epoch(str(mtime or "")),
                    "transcript_path": str(t_path),
                    "backend_source": "antigravity",
                })
        except Exception:
            pass

    if not sessions and brain_dir.is_dir():
        for entry in sorted(brain_dir.iterdir(), key=lambda p: p.stat().st_mtime, reverse=True):
            t_path = entry / ".system_generated" / "logs" / "transcript.jsonl"
            if not t_path.is_file():
                continue
            cid_s = entry.name
            sessions.append({
                "id": cid_s,
                "thread_id": f"ag-{cid_s}",
                "title": f"AntiGem Chat {cid_s[:8]}",
                "project_name": "jarvis-core",
                "step_count": 0,
                "updated_at": float(t_path.stat().st_mtime),
                "transcript_path": str(t_path),
                "backend_source": "antigravity",
            })

    return sessions[:max(1, limit)]


def export_antigem_chat(
    chat_id: str = "",
    data_dir: Path | str | None = None,
    max_messages: int = 120,
) -> dict[str, Any]:
    base = Path(data_dir) if data_dir else DEFAULT_ANTIGEM_DIR
    sessions = list_antigem_sessions(base, limit=80)
    target = (chat_id or "").strip()

    chosen: dict[str, Any] | None = None
    if target:
        norm = target[3:] if target.startswith("ag-") else target
        for s in sessions:
            if s["id"] == norm or norm.lower() in s["title"].lower():
                chosen = s
                break
        if chosen is None:
            t_path = base / "brain" / norm / ".system_generated" / "logs" / "transcript.jsonl"
            if t_path.is_file():
                chosen = {
                    "id": norm,
                    "thread_id": f"ag-{norm}",
                    "title": f"AntiGem Chat {norm[:8]}",
                    "project_name": "jarvis-core",
                    "updated_at": float(t_path.stat().st_mtime),
                    "transcript_path": str(t_path),
                    "backend_source": "antigravity",
                }
    elif sessions:
        for s in sessions:
            if "movie script generation request" in s["title"].lower():
                chosen = s
                break
        if chosen is None:
            chosen = sessions[0]

    if chosen is None:
        return {"ok": False, "error": "No AntiGem transcript found"}

    t_path = Path(chosen["transcript_path"])
    messages: list[dict[str, Any]] = []
    pending_assistant: dict[str, Any] | None = None
    last_provider = "antigravity"
    last_model = "gemini-4-hydrogen-xhigh"

    def flush_assistant() -> None:
        nonlocal pending_assistant
        if pending_assistant and pending_assistant.get("content", "").strip():
            messages.append(pending_assistant)
        pending_assistant = None

    with t_path.open("r", encoding="utf-8", errors="replace") as fh:
        for raw_line in fh:
            line = raw_line.strip()
            if not line:
                continue
            try:
                entry = json.loads(line)
            except Exception:
                continue
            source = str(entry.get("source", ""))
            etype = str(entry.get("type", ""))
            step_idx = int(entry.get("step_index", len(messages)) or len(messages))
            ts = _iso_to_epoch(str(entry.get("created_at", "")), float(chosen.get("updated_at") or 0.0))

            if source == "USER_EXPLICIT":
                flush_assistant()
                utext = clean_antigem_user_text(str(entry.get("content", "")), entry.get("media"))
                if not utext:
                    continue
                if len(utext) > 12000:
                    utext = utext[:12000] + "\n...[truncated]"
                messages.append({
                    "id": f"ag-{chosen['id'][:8]}-u-{step_idx}",
                    "role": "user",
                    "content": utext,
                    "thought_text": "",
                    "provider_id": "",
                    "model_id": "",
                    "tokens_in": 0,
                    "tokens_out": 0,
                    "created_at": ts,
                })
            elif source == "MODEL" and etype == "PLANNER_RESPONSE":
                body = str(entry.get("content", "")).strip()
                if not body:
                    continue
                prov, mod = _normalize_model_name(str(entry.get("model", "")))
                last_provider, last_model = prov, mod
                if len(body) > 20000:
                    body = body[:20000] + "\n...[truncated]"
                thought = str(entry.get("thinking", "") or "").strip()
                if len(thought) > 4000:
                    thought = thought[:4000] + "..."
                tin = int(entry.get("input_tokens") or 0)
                tout = int(entry.get("output_tokens") or 0)
                pending_assistant = {
                    "id": f"ag-{chosen['id'][:8]}-a-{step_idx}",
                    "role": "assistant",
                    "content": body,
                    "thought_text": thought,
                    "provider_id": prov,
                    "model_id": mod,
                    "tokens_in": tin,
                    "tokens_out": tout,
                    "created_at": ts,
                }

    flush_assistant()
    total_count = len(messages)
    if max_messages > 0 and len(messages) > max_messages:
        start_idx = len(messages) - max_messages
        if start_idx > 0 and messages[start_idx].get("role") == "assistant":
            start_idx -= 1
        messages = messages[start_idx:]

    # Ensure strictly increasing created_at so SQLite ORDER BY created_at ASC is deterministic
    prev_ts = 0.0
    for msg in messages:
        mts = float(msg.get("created_at") or 0.0)
        if mts <= prev_ts:
            mts = prev_ts + 0.001
        msg["created_at"] = mts
        prev_ts = mts

    created_at = float(messages[0]["created_at"]) if messages else float(chosen.get("updated_at") or 0.0)
    updated_at = float(messages[-1]["created_at"]) if messages else float(chosen.get("updated_at") or 0.0)
    return {
        "ok": True,
        "thread": {
            "id": chosen["thread_id"],
            "source_id": chosen["id"],
            "title": chosen["title"],
            "project_name": chosen["project_name"],
            "backend_source": "antigravity",
            "active_provider": last_provider,
            "active_model": last_model,
            "created_at": created_at,
            "updated_at": updated_at,
        },
        "total_messages": total_count,
        "imported_count": len(messages),
        "messages": messages,
    }
