"""Encrypted Email-Based Cloud Account & Workspace Sync (Firebase RTDB + PBKDF2-HMAC-SHA256).

Uses identical key derivation & Encrypt-then-MAC envelope across Python Core (.deb/Termux),
Android Java (JarvisCloudSync.java), and GitHub Pages Web App (Jarvis-app/app.html), so signing
in with the same Email + Password opens the exact same Chats, MCPs, Skills, Providers & Memories.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import time
import urllib.error
import urllib.request
from typing import Any

from .db import JarvisDatabase
from .vault import SecretVault

FIREBASE_RTDB_URL = "https://jarvis-8381b-default-rtdb.firebaseio.com"
PBKDF2_ITERS = 32000


def _norm_email(email: str) -> str:
    return (email or "").strip().lower()


def account_id_for_email(email: str) -> str:
    norm = _norm_email(email)
    return hashlib.sha256(f"jarvis-email-v1:{norm}".encode("utf-8")).hexdigest()[:32]


def derive_keys(email: str, password: str) -> tuple[bytes, bytes, str]:
    norm = _norm_email(email)
    salt = f"jarvis-cloud-salt:{norm}".encode("utf-8")
    dk = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, PBKDF2_ITERS, dklen=64)
    enc_key = dk[:32]
    auth_key = dk[32:]
    verifier = hmac.new(auth_key, f"verify:{norm}".encode("utf-8"), hashlib.sha256).hexdigest()
    return enc_key, auth_key, verifier


def _xor_keystream(enc_key: bytes, nonce: bytes, data: bytes) -> bytes:
    out = bytearray(len(data))
    blk = 0
    pos = 0
    n_len = len(data)
    while pos < n_len:
        ctr = blk.to_bytes(4, "big")
        pad = hmac.new(enc_key, nonce + ctr, hashlib.sha256).digest()
        take = min(32, n_len - pos)
        for i in range(take):
            out[pos + i] = data[pos + i] ^ pad[i]
        pos += take
        blk += 1
    return bytes(out)


def encrypt_payload(enc_key: bytes, auth_key: bytes, obj: dict[str, Any]) -> str:
    plain = json.dumps(obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    nonce = os.urandom(16)
    cipher = _xor_keystream(enc_key, nonce, plain)
    mac = hmac.new(auth_key, b"v1|" + nonce + cipher, hashlib.sha256).digest()
    return (
        "v1:"
        + base64.b64encode(nonce).decode("ascii")
        + ":"
        + base64.b64encode(cipher).decode("ascii")
        + ":"
        + base64.b64encode(mac).decode("ascii")
    )


def decrypt_payload(enc_key: bytes, auth_key: bytes, envelope: str) -> dict[str, Any]:
    parts = (envelope or "").split(":")
    if len(parts) != 4 or parts[0] != "v1":
        raise ValueError("Unsupported encrypted cloud envelope")
    nonce = base64.b64decode(parts[1])
    cipher = base64.b64decode(parts[2])
    mac = base64.b64decode(parts[3])
    expected = hmac.new(auth_key, b"v1|" + nonce + cipher, hashlib.sha256).digest()
    if not hmac.compare_digest(mac, expected):
        raise ValueError("Invalid password or tampered cloud data")
    plain = _xor_keystream(enc_key, nonce, cipher)
    return json.loads(plain.decode("utf-8"))


def _http_json(url: str, method: str = "GET", body: dict[str, Any] | None = None, timeout: int = 18) -> Any:
    raw_bytes = json.dumps(body, separators=(",", ":"), ensure_ascii=False).encode("utf-8") if body is not None else None
    hdrs = {"Accept": "application/json", "User-Agent": "JarvisOS-CloudSync/1.0"}
    if raw_bytes is not None:
        hdrs["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=raw_bytes, headers=hdrs, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read().decode("utf-8", errors="replace").strip()
        return json.loads(raw) if raw and raw != "null" else None


def export_sync_snapshot(db: JarvisDatabase, vault: SecretVault, email: str = "", display_name: str = "") -> dict[str, Any]:
    threads = db.list_threads()[:40]
    chats: list[dict[str, Any]] = []
    for th in threads:
        tid = str(th.get("id") or "")
        msgs = db.get_messages(tid)[-35:]
        compact_msgs = [
            {
                "id": str(m.get("id") or ""),
                "role": str(m.get("role") or "user"),
                "content": str(m.get("content") or "")[:6000],
                "provider_id": str(m.get("provider_id") or ""),
                "model_id": str(m.get("model_id") or ""),
                "created_at": float(m.get("created_at") or time.time()),
            }
            for m in msgs
            if m.get("role") in ("user", "assistant")
        ]
        chats.append({
            "id": tid,
            "title": str(th.get("title") or "New Chat")[:80],
            "project_name": str(th.get("project_name") or "default"),
            "active_provider": str(th.get("active_provider") or "auto"),
            "active_model": str(th.get("active_model") or "auto"),
            "created_at": float(th.get("created_at") or time.time()),
            "updated_at": float(th.get("updated_at") or time.time()),
            "messages": compact_msgs,
        })

    # Sync non-builtin MCP states + custom/token MCPs (never bloat with 11,000 disabled defaults)
    mcp_states: list[dict[str, Any]] = []
    for m in db.list_mcp_servers():
        sid = str(m.get("id") or "")
        if not sid or m.get("transport") == "builtin":
            continue
        tok = (
            vault.get_platform_secret(f"mcp:{sid}").get("token")
            or vault.get_oauth_token(sid)
            or vault.get_platform_secret(sid).get("token")
            or ""
        )
        is_custom = sid.startswith("mcp_")
        if bool(m.get("enabled")) or bool(tok) or is_custom:
            mcp_states.append({
                "id": sid,
                "name": str(m.get("name") or sid),
                "transport": str(m.get("transport") or "http"),
                "command_or_url": str(m.get("command_or_url") or ""),
                "auth_type": str(m.get("auth_type") or "none"),
                "oauth_url": str(m.get("oauth_url") or ""),
                "enabled": bool(m.get("enabled")),
                "token": str(tok),
                "custom": is_custom,
            })

    provider_keys: dict[str, list[str]] = {}
    for p in db.list_providers():
        pid = str(p.get("id") or "")
        keys = vault.get_provider_keys(pid)
        if keys:
            provider_keys[pid] = keys

    skills = [
        {
            "id": str(s.get("id") or ""),
            "name": str(s.get("name") or ""),
            "description": str(s.get("description") or "")[:240],
            "instructions": str(s.get("instructions") or "")[:1200],
            "enabled": int(s.get("enabled", 1)),
            "updated_at": float(s.get("updated_at") or time.time()),
        }
        for s in db.list_skills()[:120]
    ]

    all_settings = db.get_all_settings()
    sync_settings = {
        k: all_settings[k]
        for k in ("theme_id", "ai_reply_language", "active_provider", "active_model", "active_agent", "sponsor_ad_url")
        if k in all_settings
    }

    return {
        "schema": 1,
        "email": _norm_email(email or all_settings.get("cloud_email", "")),
        "display_name": display_name or all_settings.get("cloud_name", ""),
        "updated_at": time.time(),
        "chats": chats,
        "mcp_states": mcp_states[:400],
        "skills": skills,
        "slash_commands": db.list_slash_commands()[:80],
        "provider_keys": provider_keys,
        "memories": [
            {"title": m.get("title", ""), "content": str(m.get("content", ""))[:600], "scope": m.get("scope", "global"), "mode": m.get("mode", "always")}
            for m in db.list_memories()[:60]
        ],
        "notes": [
            {"id": n.get("id", ""), "title": n.get("title", ""), "body": str(n.get("body", ""))[:1200]}
            for n in db.list_notes()[:40]
        ],
        "settings": sync_settings,
    }


def merge_sync_snapshot(db: JarvisDatabase, vault: SecretVault, snap: dict[str, Any]) -> dict[str, int]:
    restored = {"chats": 0, "messages": 0, "mcps": 0, "skills": 0, "providers": 0}
    if not isinstance(snap, dict):
        return restored

    with db._connect() as conn:
        for ch in snap.get("chats") or []:
            tid = str(ch.get("id") or "").strip()
            if not tid:
                continue
            existing = conn.execute("SELECT updated_at FROM threads WHERE id = ?", (tid,)).fetchone()
            c_upd = float(ch.get("updated_at") or time.time())
            if not existing:
                conn.execute(
                    """
                    INSERT INTO threads (id, title, project_name, backend_source, active_provider, active_model, created_at, updated_at)
                    VALUES (?, ?, ?, 'jarvis_cloud', ?, ?, ?, ?)
                    """,
                    (
                        tid,
                        str(ch.get("title") or "Cloud Chat")[:80],
                        str(ch.get("project_name") or "default"),
                        str(ch.get("active_provider") or "auto"),
                        str(ch.get("active_model") or "auto"),
                        float(ch.get("created_at") or c_upd),
                        c_upd,
                    ),
                )
                conn.execute("INSERT OR IGNORE INTO task_checkpoints (thread_id, updated_at) VALUES (?, ?)", (tid, c_upd))
                restored["chats"] += 1
            elif c_upd > float(existing["updated_at"] or 0):
                conn.execute(
                    "UPDATE threads SET title = ?, active_provider = ?, active_model = ?, updated_at = ? WHERE id = ?",
                    (
                        str(ch.get("title") or "Cloud Chat")[:80],
                        str(ch.get("active_provider") or "auto"),
                        str(ch.get("active_model") or "auto"),
                        c_upd,
                        tid,
                    ),
                )
            for msg in ch.get("messages") or []:
                mid = str(msg.get("id") or "").strip()
                if not mid:
                    continue
                cur = conn.execute("SELECT 1 FROM messages WHERE id = ?", (mid,)).fetchone()
                if not cur:
                    conn.execute(
                        """
                        INSERT INTO messages (
                            id, thread_id, role, content, thought_text, thought_ms,
                            tool_calls_json, tool_results_json, edited_files_json, steps_json,
                            provider_id, model_id, tokens_in, tokens_out, created_at
                        ) VALUES (?, ?, ?, ?, '', 0, '[]', '[]', '[]', '[]', ?, ?, 0, 0, ?)
                        """,
                        (
                            mid,
                            tid,
                            str(msg.get("role") or "user"),
                            str(msg.get("content") or ""),
                            str(msg.get("provider_id") or ""),
                            str(msg.get("model_id") or ""),
                            float(msg.get("created_at") or c_upd),
                        ),
                    )
                    restored["messages"] += 1

    for mc in snap.get("mcp_states") or []:
        sid = str(mc.get("id") or "").strip()
        if not sid:
            continue
        if mc.get("custom") or mc.get("command_or_url"):
            db.register_mcp_server(
                sid,
                str(mc.get("name") or sid),
                str(mc.get("transport") or "http"),
                str(mc.get("command_or_url") or ""),
                env={"auth_type": mc.get("auth_type", "oauth_or_token"), "oauth_url": mc.get("oauth_url", "")},
            )
        db.toggle_mcp_server(sid, bool(mc.get("enabled", True)))
        tok = str(mc.get("token") or "").strip()
        if tok:
            vault.set_platform_secret(f"mcp:{sid}", {"token": tok})
        restored["mcps"] += 1

    for pid, keys in (snap.get("provider_keys") or {}).items():
        if isinstance(keys, list) and keys:
            merged = list(dict.fromkeys([*vault.get_provider_keys(pid), *[str(k) for k in keys if k]]))
            vault.set_provider_keys(pid, merged)
            db.ensure_catalog_provider_in_db(pid)
            restored["providers"] += 1

    for sk in snap.get("skills") or []:
        nm = str(sk.get("name") or "").strip()
        if nm:
            db.save_skill(nm, str(sk.get("description") or ""), str(sk.get("instructions") or ""), skill_id=str(sk.get("id") or ""))
            restored["skills"] += 1

    for sc in snap.get("slash_commands") or []:
        if sc.get("cmd"):
            db.save_slash_command(str(sc["cmd"]), str(sc.get("title") or ""), str(sc.get("prompt_template") or ""))

    for mem in snap.get("memories") or []:
        if mem.get("title") and mem.get("content"):
            db.save_memory(str(mem["title"]), str(mem["content"]), scope=str(mem.get("scope") or "global"), mode=str(mem.get("mode") or "always"))

    for nt in snap.get("notes") or []:
        if nt.get("title"):
            db.upsert_note(str(nt["title"]), str(nt.get("body") or ""), note_id=str(nt.get("id") or "") or None)

    for k, v in (snap.get("settings") or {}).items():
        if k and v is not None:
            db.set_setting(str(k), str(v))

    return restored


def _merge_two_snapshots(local_snap: dict[str, Any], cloud_snap: dict[str, Any]) -> dict[str, Any]:
    """Merge local and cloud snapshots without dropping threads from either device."""
    by_tid: dict[str, dict[str, Any]] = {}
    for ch in (cloud_snap.get("chats") or []) + (local_snap.get("chats") or []):
        tid = str(ch.get("id") or "")
        if not tid:
            continue
        prev = by_tid.get(tid)
        if not prev:
            by_tid[tid] = dict(ch)
        else:
            seen_mid = {str(m.get("id")): m for m in prev.get("messages") or []}
            for m in ch.get("messages") or []:
                seen_mid[str(m.get("id"))] = m
            merged_msgs = sorted(seen_mid.values(), key=lambda x: float(x.get("created_at") or 0))[-40:]
            use_newer = float(ch.get("updated_at") or 0) >= float(prev.get("updated_at") or 0)
            base = dict(ch if use_newer else prev)
            base["messages"] = merged_msgs
            by_tid[tid] = base

    mcp_map: dict[str, dict[str, Any]] = {}
    for m in (cloud_snap.get("mcp_states") or []) + (local_snap.get("mcp_states") or []):
        if m.get("id"):
            prev_m = mcp_map.get(m["id"], {})
            merged_m = {**prev_m, **m}
            if not merged_m.get("token") and prev_m.get("token"):
                merged_m["token"] = prev_m["token"]
            mcp_map[m["id"]] = merged_m

    skill_map: dict[str, dict[str, Any]] = {}
    for s in (cloud_snap.get("skills") or []) + (local_snap.get("skills") or []):
        k = str(s.get("name") or s.get("id") or "").lower()
        if k:
            skill_map[k] = s

    pkey_map: dict[str, list[str]] = {}
    for src in (cloud_snap.get("provider_keys") or {}, local_snap.get("provider_keys") or {}):
        for pid, ks in src.items():
            pkey_map[pid] = list(dict.fromkeys([*pkey_map.get(pid, []), *[str(x) for x in ks if x]]))

    return {
        **cloud_snap,
        **local_snap,
        "updated_at": time.time(),
        "chats": sorted(by_tid.values(), key=lambda x: float(x.get("updated_at") or 0), reverse=True)[:40],
        "mcp_states": list(mcp_map.values())[:400],
        "skills": list(skill_map.values())[:120],
        "provider_keys": pkey_map,
    }


def cloud_login_and_sync(
    db: JarvisDatabase,
    vault: SecretVault,
    email: str,
    password: str,
    display_name: str = "",
) -> dict[str, Any]:
    clean_email = _norm_email(email)
    if "@" not in clean_email or "." not in clean_email.split("@", 1)[-1]:
        return {"ok": False, "error": "Enter a valid email address."}
    if len(password or "") < 4:
        return {"ok": False, "error": "Password must be at least 4 characters."}

    acct_id = account_id_for_email(clean_email)
    enc_key, auth_key, verifier = derive_keys(clean_email, password)
    url = f"{FIREBASE_RTDB_URL}/jarvis_cloud_v1/{acct_id}.json"

    existing = _http_json(url, method="GET")
    restored = {"chats": 0, "messages": 0, "mcps": 0, "skills": 0, "providers": 0}
    mode = "created"

    if isinstance(existing, dict) and existing.get("verifier"):
        if not hmac.compare_digest(str(existing["verifier"]), verifier):
            return {"ok": False, "error": "Incorrect password for this email account."}
        mode = "synced"
        cloud_snap = decrypt_payload(enc_key, auth_key, str(existing.get("payload") or ""))
        restored = merge_sync_snapshot(db, vault, cloud_snap)
        local_snap = export_sync_snapshot(db, vault, clean_email, display_name or str(cloud_snap.get("display_name") or ""))
        final_snap = _merge_two_snapshots(local_snap, cloud_snap)
    else:
        final_snap = export_sync_snapshot(db, vault, clean_email, display_name or clean_email.split("@")[0])

    envelope = encrypt_payload(enc_key, auth_key, final_snap)
    _http_json(
        url,
        method="PUT",
        body={"v": 1, "verifier": verifier, "updated_at": time.time(), "payload": envelope},
    )

    db.set_setting("cloud_email", clean_email)
    db.set_setting("cloud_name", str(final_snap.get("display_name") or clean_email.split("@")[0]))
    db.set_setting("cloud_account_id", acct_id)
    db.set_setting("cloud_last_sync", str(int(time.time())))
    vault.set_platform_secret("cloud_sync_auth", {
        "email": clean_email,
        "enc_b64": base64.b64encode(enc_key).decode("ascii"),
        "auth_b64": base64.b64encode(auth_key).decode("ascii"),
        "verifier": verifier,
    })
    db.upsert_saved_account(
        email=clean_email,
        name=str(final_snap.get("display_name") or clean_email.split("@")[0]),
        provider="jarvis_cloud",
        plan_label="Email Cloud Sync",
        secret_ref=acct_id,
        activate=True,
    )
    return {
        "ok": True,
        "mode": mode,
        "email": clean_email,
        "display_name": db.get_setting("cloud_name", ""),
        "account_id": acct_id,
        "restored": restored,
        "message": (
            f"Signed in as {clean_email}! Synced {len(final_snap.get('chats', []))} chats, "
            f"{len(final_snap.get('mcp_states', []))} MCPs & {len(final_snap.get('skills', []))} skills."
        ),
    }


def cloud_sync_now(db: JarvisDatabase, vault: SecretVault, op: str = "sync") -> dict[str, Any]:
    sec = vault.get_platform_secret("cloud_sync_auth")
    email = _norm_email(str(sec.get("email") or db.get_setting("cloud_email", "")))
    if op == "logout":
        db.set_setting("cloud_email", "")
        db.set_setting("cloud_account_id", "")
        vault.set_platform_secret("cloud_sync_auth", {})
        return {"ok": True, "logged_in": False, "message": "Signed out of Cloud Email Sync."}

    if not email or not sec.get("enc_b64") or not sec.get("auth_b64") or not sec.get("verifier"):
        return {"ok": False, "error": "Sign in with Email + Password first."}

    acct_id = account_id_for_email(email)
    enc_key = base64.b64decode(str(sec["enc_b64"]))
    auth_key = base64.b64decode(str(sec["auth_b64"]))
    verifier = str(sec["verifier"])
    url = f"{FIREBASE_RTDB_URL}/jarvis_cloud_v1/{acct_id}.json"

    existing = _http_json(url, method="GET")
    restored = {"chats": 0, "messages": 0, "mcps": 0, "skills": 0, "providers": 0}
    local_snap = export_sync_snapshot(db, vault, email, db.get_setting("cloud_name", ""))
    final_snap = local_snap

    if isinstance(existing, dict) and existing.get("payload") and op in ("sync", "pull"):
        cloud_snap = decrypt_payload(enc_key, auth_key, str(existing["payload"]))
        restored = merge_sync_snapshot(db, vault, cloud_snap)
        if op == "sync":
            final_snap = _merge_two_snapshots(local_snap, cloud_snap)

    if op in ("sync", "push"):
        envelope = encrypt_payload(enc_key, auth_key, final_snap)
        _http_json(
            url,
            method="PUT",
            body={"v": 1, "verifier": verifier, "updated_at": time.time(), "payload": envelope},
        )
    db.set_setting("cloud_last_sync", str(int(time.time())))
    return {
        "ok": True,
        "logged_in": True,
        "email": email,
        "restored": restored,
        "chats": len(final_snap.get("chats", [])),
        "mcps": len(final_snap.get("mcp_states", [])),
        "skills": len(final_snap.get("skills", [])),
        "message": f"Cloud synced cleanly for {email}!",
    }


def get_cloud_status(db: JarvisDatabase, vault: SecretVault) -> dict[str, Any]:
    sec = vault.get_platform_secret("cloud_sync_auth")
    email = _norm_email(str(sec.get("email") or db.get_setting("cloud_email", "")))
    return {
        "ok": True,
        "logged_in": bool(email and sec.get("enc_b64")),
        "email": email,
        "display_name": db.get_setting("cloud_name", ""),
        "last_sync": db.get_setting("cloud_last_sync", ""),
    }
