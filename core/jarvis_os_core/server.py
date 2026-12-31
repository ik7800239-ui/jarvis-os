"""Lightweight Local HTTP JSON/Bridge Server for JarvisOS (Termux, Linux & Android PC-Connect)."""

from __future__ import annotations

import http.server
import json
import mimetypes
import os
import re
import shutil
import socketserver
import subprocess
import threading
import time
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

from . import __version__
from .agent import JarvisAgent
from .agy_runner import _is_antigem_home, find_agy_binary, sync_agy_mcp_config
from .antigem_sync import export_antigem_chat, list_antigem_sessions
from .brain_sync import export_backup_archive, sync_brain
from .cloud_sync import cloud_login_and_sync, cloud_sync_now, get_cloud_status
from .config import (
    BUILTIN_AGENTS,
    BUILTIN_THEMES,
    LANGUAGE_CATALOG,
    PET_PRESETS,
    get_skills_catalog_summary,
    load_skill_plugin_detail,
    search_skills_catalog,
)
from .db import JarvisDatabase
from .oauth import build_google_pkce_auth_url, poll_github_device_token, start_github_device_flow, wait_google_pkce_callback
from .pty_bridge import PtyManager
from .vault import SecretVault


class ThreadedHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    pty_mgr: PtyManager


def _find_agy_bin() -> str:
    return find_agy_binary()


def _enriched_mcp_list(db_inst: JarvisDatabase, vault_inst: SecretVault) -> list[dict[str, Any]]:
    settings = db_inst.get_all_settings()
    gh_tok = str(vault_inst.get_platform_secret("github").get("token") or (vault_inst.get_oauth_token("github_oauth") or {}).get("access_token") or "")
    google_tok = str((vault_inst.get_oauth_token("google_oauth") or {}).get("access_token") or "")
    hf_tok = str(
        vault_inst.get_platform_secret("mcp:huggingface").get("token")
        or (vault_inst.get_oauth_token("huggingface") or {}).get("access_token")
        or vault_inst.get_platform_secret("huggingface").get("token")
        or ""
    )
    out = []
    for m in db_inst.list_mcp_servers():
        sid = str(m.get("id") or "")
        cu = str(m.get("command_or_url") or "")
        auth_type = str(m.get("auth_type") or "none")
        transport = str(m.get("transport") or "http")
        ov = vault_inst.get_oauth_token(sid)
        tok = str(
            vault_inst.get_platform_secret(f"mcp:{sid}").get("token")
            or (ov.get("access_token") if isinstance(ov, dict) else ov)
            or ""
        )
        if not tok and sid == "github":
            tok = gh_tok
        if not tok and (sid.startswith("google_") or sid == "stitch"):
            tok = google_tok
        if not tok and (sid == "hfspace_video" or sid.startswith("hf_") or sid == "huggingface" or "mcp-hfspace" in cu or cu.startswith("hfmodel://")):
            tok = hf_tok
        has_tok = bool(tok)
        raw_probed = bool(settings.get(f"mcp_probed:{sid}", ""))
        probed_live = (transport == "builtin") or (raw_probed and (auth_type == "none" or has_tok))
        out.append({
            **m,
            "has_token": has_tok,
            "probed_ready": probed_live,
            "signed_in": (transport == "builtin") or has_tok or (transport == "http" and auth_type == "none" and probed_live),
        })
    return out


def create_server(
    host: str = "127.0.0.1",
    port: int = 18765,
    db: JarvisDatabase | None = None,
    vault: SecretVault | None = None,
) -> ThreadedHTTPServer:
    db_inst = db or JarvisDatabase()
    vault_inst = vault or SecretVault()
    agent = JarvisAgent(db=db_inst, vault=vault_inst)
    pty_mgr = PtyManager()

    class Handler(http.server.BaseHTTPRequestHandler):
        def _send_json(self, code: int, obj: Any) -> None:
            raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, Authorization")
            self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _read_json(self) -> dict[str, Any]:
            length = int(self.headers.get("Content-Length", "0") or 0)
            if length <= 0:
                return {}
            raw = self.rfile.read(length).decode("utf-8", errors="replace")
            return json.loads(raw) if raw.strip() else {}

        def _send_media_file(self, fp: Path, send_body: bool = True) -> None:
            if not fp.is_file():
                self._send_json(404, {"ok": False, "error": "Media file not found"})
                return
            size = fp.stat().st_size
            ctype = mimetypes.guess_type(str(fp))[0] or ("video/mp4" if fp.suffix.lower() in (".mp4", ".mov", ".m4v") else "application/octet-stream")
            rng = str(self.headers.get("Range") or "").strip()
            start, end = 0, max(0, size - 1)
            status = 200
            if rng.lower().startswith("bytes=") and size > 0:
                spec = rng.split("=", 1)[1].split(",", 1)[0].strip()
                p_s, _, p_e = spec.partition("-")
                try:
                    if p_s and p_e:
                        start, end = int(p_s), int(p_e)
                    elif p_s:
                        start, end = int(p_s), size - 1
                    elif p_e:
                        suf = int(p_e)
                        start, end = max(0, size - suf), size - 1
                    start = max(0, min(start, size - 1))
                    end = max(start, min(end, size - 1))
                    status = 206
                except Exception:
                    start, end, status = 0, max(0, size - 1), 200
            clen = (end - start + 1) if size > 0 else 0
            self.send_response(status)
            self.send_header("Content-Type", ctype)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Cache-Control", "no-store")
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.send_header("Content-Length", str(clen))
            self.end_headers()
            if not send_body or clen == 0:
                return
            with fp.open("rb") as f:
                f.seek(start)
                rem = clen
                while rem > 0:
                    chunk = f.read(min(65536, rem))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    rem -= len(chunk)

        def do_OPTIONS(self) -> None:  # noqa: N802
            self._send_json(200, {"ok": True})

        def do_HEAD(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            qs = urllib.parse.parse_qs(parsed.query)
            if path.startswith("/api/media/vault/"):
                fname = Path(urllib.parse.unquote(path[len("/api/media/vault/"):])).name
                fp = Path(os.environ.get("JARVIS_OS_HOME", str(Path.home() / ".jarvis-os"))) / "media_vault" / fname
                self._send_media_file(fp, send_body=False)
                return
            if path == "/api/media/file":
                raw_p = (qs.get("path") or [""])[0]
                if raw_p:
                    self._send_media_file(Path(os.path.expanduser(raw_p)), send_body=False)
                    return
            self._send_json(404, {"ok": False, "error": "Not found"})

        def do_GET(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            qs = urllib.parse.parse_qs(parsed.query)
            try:
                if path.startswith("/api/media/vault/"):
                    fname = Path(urllib.parse.unquote(path[len("/api/media/vault/"):])).name
                    fp = Path(os.environ.get("JARVIS_OS_HOME", str(Path.home() / ".jarvis-os"))) / "media_vault" / fname
                    self._send_media_file(fp, send_body=True)
                    return
                if path == "/api/media/file":
                    raw_p = (qs.get("path") or [""])[0]
                    if raw_p:
                        self._send_media_file(Path(os.path.expanduser(raw_p)), send_body=True)
                        return
                    self._send_json(404, {"ok": False, "error": "Media file not found"})
                    return
                if path == "/api/health":
                    h_str = str(Path.home())
                    env_kind = "termux" if "com.termux" in h_str else ("antigem" if _is_antigem_home() else "linux")
                    self._send_json(200, {
                        "ok": True,
                        "app": "JarvisOS",
                        "service": "jarvis-termux-bridge",
                        "version": __version__,
                        "bridge_version": "8.5.0",
                        "env": env_kind,
                        "db_path": str(db_inst.db_path),
                    })
                    return
                if path == "/api/bootstrap":
                    self._send_json(200, {
                        "ok": True,
                        "settings": db_inst.get_all_settings(),
                        "agents": BUILTIN_AGENTS,
                        "providers": db_inst.list_providers(),
                        "vault": vault_inst.list_masked_summary(),
                        "threads": db_inst.list_threads(),
                        "themes": BUILTIN_THEMES,
                        "pets": PET_PRESETS,
                        "languages": LANGUAGE_CATALOG,
                        "memories": db_inst.list_memories(),
                        "notes": db_inst.list_notes(),
                        "mcp_servers": _enriched_mcp_list(db_inst, vault_inst),
                        "saved_accounts": db_inst.list_saved_accounts(),
                        "skills": db_inst.list_skills(),
                        "skills_catalog_stats": get_skills_catalog_summary().get("stats", {}),
                        "featured_skill_repos": get_skills_catalog_summary().get("repos", []),
                        "cloud_auth": get_cloud_status(db_inst, vault_inst),
                        "slash_commands": db_inst.list_slash_commands(),
                        "schedules": db_inst.list_schedules(),
                    })
                    return
                if path == "/api/cli/status":
                    agy_bin = _find_agy_bin()
                    agy_ver = ""
                    if agy_bin:
                        try:
                            p = subprocess.run([agy_bin, "--version"], capture_output=True, text=True, timeout=4)
                            agy_ver = (p.stdout or p.stderr or "").strip().splitlines()[0] if (p.stdout or p.stderr) else ""
                        except Exception:
                            agy_ver = ""
                    bins = {b: bool(shutil.which(b) or (Path.home() / ".local" / "bin" / b).is_file()) for b in ("bash", "python3", "git", "node", "curl", "aider", "opencode", "claude", "codex", "gemini", "agy")}
                    self._send_json(200, {"ok": True, "agy_bin": agy_bin, "agy_version": agy_ver, "bins": bins})
                    return
                if path == "/api/agy/status":
                    force = (qs.get("refresh") or ["0"])[0] in ("1", "true", "yes")
                    self._send_json(200, agent.agy.get_status(force_refresh=force))
                    return
                if path == "/api/agy/login/status":
                    self._send_json(200, agent.agy.get_login_status())
                    return
                if path == "/api/agy/job":
                    jid = (qs.get("id") or [""])[0]
                    since = int((qs.get("since") or ["0"])[0] or 0)
                    wait_ms = int((qs.get("wait_ms") or ["0"])[0] or 0)
                    self._send_json(200, agent.agy.get_job(jid, since=since, wait_ms=wait_ms))
                    return
                if path == "/api/antigem/sessions":
                    limit = int((qs.get("limit") or ["30"])[0] or 30)
                    self._send_json(200, {"ok": True, "sessions": list_antigem_sessions(limit=limit)})
                    return
                if path == "/api/antigem/import":
                    cid = (qs.get("id") or [""])[0]
                    limit = int((qs.get("max_messages") or qs.get("limit") or ["120"])[0] or 120)
                    self._send_json(200, export_antigem_chat(chat_id=cid, max_messages=limit))
                    return
                if path == "/api/skills-catalog/activate":
                    iid = str(body.get("item_id") or body.get("id") or "").strip()
                    kind_v = str(body.get("kind") or "")
                    det = load_skill_plugin_detail(iid, kind=kind_v)
                    if not det.get("ok"):
                        self._send_json(404, det)
                        return
                    ent = det.get("entry") or {}
                    sname = str(ent.get("n") or iid)
                    sdesc = f"[{ent.get('s', 'catalog')}] {ent.get('d', '')}"[:240]
                    sinst = (
                        f"Catalog {ent.get('k', 'skill')} '{sname}' ({ent.get('s', '')}). "
                        + (f"Path: {det['resolved_path']}. " if det.get("resolved_path") else "")
                        + (f"Scripts: {', '.join(det['scripts'])}. " if det.get("scripts") else "")
                        + str(det.get("content") or ent.get("d") or "")[:900]
                    )
                    sk = db_inst.save_skill(sname, sdesc, sinst)
                    self._send_json(200, {"ok": True, "skill": sk, "skills": db_inst.list_skills(), "detail": det})
                    return

                if path == "/api/cloud-sync":
                    act = str(body.get("action") or "login").strip().lower()
                    if act == "login":
                        res = cloud_login_and_sync(
                            db_inst,
                            vault_inst,
                            str(body.get("email") or ""),
                            str(body.get("password") or ""),
                            str(body.get("display_name") or ""),
                        )
                    else:
                        res = cloud_sync_now(db_inst, vault_inst, op=act)
                    self._send_json(200, res)
                    return

                if path == "/api/accounts":
                    prov = (qs.get("provider") or [""])[0]
                    self._send_json(200, {"ok": True, "accounts": db_inst.list_saved_accounts(prov)})
                    return
                if path == "/api/skills":
                    self._send_json(200, {"ok": True, "skills": db_inst.list_skills()})
                    return
                if path == "/api/skills-catalog":
                    q = (qs.get("q") or [""])[0]
                    k = (qs.get("kind") or ["all"])[0]
                    lim = int((qs.get("limit") or ["40"])[0] or 40)
                    off = int((qs.get("offset") or ["0"])[0] or 0)
                    res = search_skills_catalog(query=q, kind=k, limit=lim, offset=off)
                    res["repos"] = get_skills_catalog_summary().get("repos", [])
                    self._send_json(200, res)
                    return
                if path == "/api/cloud-sync":
                    self._send_json(200, get_cloud_status(db_inst, vault_inst))
                    return
                if path == "/api/slash-commands":
                    self._send_json(200, {"ok": True, "slash_commands": db_inst.list_slash_commands()})
                    return
                if path == "/api/threads":
                    q = (qs.get("q") or [""])[0]
                    proj = (qs.get("project") or [""])[0]
                    self._send_json(200, {"ok": True, "threads": db_inst.list_threads(query=q, project=proj)})
                    return
                m_msgs = re.match(r"^/api/threads/([^/]+)/messages$", path)
                if m_msgs:
                    tid = m_msgs.group(1)
                    self._send_json(200, {
                        "ok": True,
                        "thread": db_inst.get_thread(tid),
                        "messages": db_inst.get_messages(tid),
                        "checkpoint": db_inst.get_task_checkpoint(tid),
                    })
                    return
                if path == "/api/providers":
                    self._send_json(200, {"ok": True, "providers": db_inst.list_providers(), "vault": vault_inst.list_masked_summary()})
                    return
                if path == "/api/memories":
                    self._send_json(200, {"ok": True, "memories": db_inst.list_memories()})
                    return
                if path == "/api/notes":
                    self._send_json(200, {"ok": True, "notes": db_inst.list_notes()})
                    return
                if path == "/api/mcp":
                    self._send_json(200, {"ok": True, "mcp_servers": db_inst.list_mcp_servers()})
                    return
                if path == "/api/vault/local-sync":
                    from .brain_sync import collect_local_device_bundle
                    self._send_json(200, collect_local_device_bundle(db=db_inst, vault=vault_inst))
                    return
                if path == "/api/queue":
                    tid = (qs.get("thread_id") or [""])[0]
                    self._send_json(200, {"ok": True, "queue": db_inst.list_queue(tid)})
                    return
                self._send_json(404, {"ok": False, "error": "Not found"})
            except Exception as exc:
                self._send_json(500, {"ok": False, "error": str(exc)})

        def do_POST(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            try:
                if path == "/api/social/stage_video":
                    qs = urllib.parse.parse_qs(parsed.query)
                    raw_name = Path((qs.get("name") or ["upload.mp4"])[0]).name
                    safe_name = re.sub(r"[^a-zA-Z0-9._-]", "_", raw_name) or "upload.mp4"
                    length = int(self.headers.get("Content-Length", "0") or 0)
                    stage_dir = Path(os.environ.get("JARVIS_OS_HOME", Path.home() / ".jarvis-os")) / "social" / "staged"
                    stage_dir.mkdir(parents=True, exist_ok=True)
                    dst = stage_dir / safe_name
                    raw_bytes = self.rfile.read(length) if length > 0 else b""
                    dst.write_bytes(raw_bytes)
                    self._send_json(200, {"ok": True, "path": str(dst), "bytes": len(raw_bytes)})
                    return

                body = self._read_json()

                if path == "/api/social/install_insta_repo":
                    from .social_automation import install_insta_repo
                    res = install_insta_repo()
                    if res.get("ok"):
                        db_inst.set_setting("insta_repo_installed", "1")
                        db_inst.set_setting("insta_repo_dir", res.get("repo_dir", ""))
                    self._send_json(200, res)
                    return

                if path == "/api/social/login_ig":
                    from .social_automation import login_instagram
                    res = login_instagram(
                        username=str(body.get("username") or ""),
                        password=str(body.get("password") or ""),
                        sessionid=str(body.get("sessionid") or ""),
                        repo_dir=str(body.get("repo_dir") or ""),
                    )
                    self._send_json(200, res)
                    return

                if path == "/api/social/upload_ig":
                    from .social_automation import upload_instagram_reel
                    res = upload_instagram_reel(
                        video_path=str(body.get("video_path") or ""),
                        caption=str(body.get("caption") or ""),
                        username=str(body.get("username") or ""),
                        password=str(body.get("password") or ""),
                        sessionid=str(body.get("sessionid") or ""),
                        repo_dir=str(body.get("repo_dir") or ""),
                    )
                    self._send_json(200, res)
                    return

                if path == "/api/social/upload_yt":
                    from .social_automation import upload_youtube_video
                    yt_tok = (vault_inst.get_oauth_token("google_oauth") or {}).get("access_token", "")
                    res = upload_youtube_video(
                        video_path=str(body.get("video_path") or ""),
                        title=str(body.get("title") or ""),
                        description=str(body.get("description") or ""),
                        oauth_token=str(body.get("oauth_token") or yt_tok),
                    )
                    self._send_json(200, res)
                    return

                if path == "/api/threads":
                    th = db_inst.create_thread(
                        title=body.get("title", "New Chat"),
                        project_name=body.get("project_name", "default"),
                        backend_source=body.get("backend_source", "jarvis_os"),
                        provider=body.get("provider"),
                        model=body.get("model"),
                    )
                    self._send_json(201, {"ok": True, "thread": th})
                    return

                if path == "/api/threads/switch-model":
                    db_inst.switch_thread_model(body["thread_id"], body["provider_id"], body["model_id"])
                    self._send_json(200, {"ok": True, "thread": db_inst.get_thread(body["thread_id"])})
                    return

                if path == "/api/chat":
                    tid = body.get("thread_id") or db_inst.create_thread(project_name=body.get("project_name", "default"))["id"]
                    res = agent.run_turn(
                        thread_id=tid,
                        user_text=body["prompt"],
                        working_dir=body.get("working_dir", ""),
                        provider_override=body.get("provider_id"),
                        model_override=body.get("model_id"),
                    )
                    self._send_json(200, {"ok": True, "thread_id": tid, "message": res})
                    return

                if path == "/api/settings":
                    for k, v in body.items():
                        db_inst.set_setting(k, v)
                    self._send_json(200, {"ok": True, "settings": db_inst.get_all_settings()})
                    return

                if path == "/api/providers/custom":
                    p = db_inst.add_custom_provider(
                        name=body["name"],
                        base_url=body["base_url"],
                        protocol=body.get("protocol", "openai"),
                        default_model=body.get("default_model", "gpt-4o-mini"),
                        color=body.get("color", "#06b6d4"),
                    )
                    if body.get("api_key"):
                        vault_inst.add_provider_key(p["id"], body["api_key"])
                    self._send_json(201, {"ok": True, "provider": p})
                    return

                m_key = re.match(r"^/api/providers/([^/]+)/keys$", path)
                if m_key:
                    pid = m_key.group(1)
                    if "keys" in body:
                        masked = vault_inst.set_provider_keys(pid, body["keys"])
                    else:
                        masked = vault_inst.add_provider_key(pid, body.get("api_key", ""))
                    self._send_json(200, {"ok": True, "masked_keys": masked})
                    return

                m_test = re.match(r"^/api/providers/([^/]+)/test$", path)
                if m_test:
                    self._send_json(200, agent.client.test_connection(m_test.group(1)))
                    return

                m_mod = re.match(r"^/api/providers/([^/]+)/models$", path)
                if m_mod:
                    self._send_json(200, agent.client.fetch_models(m_mod.group(1)))
                    return

                if path == "/api/oauth/github/start":
                    self._send_json(200, start_github_device_flow(body.get("client_id", "")))
                    return

                if path == "/api/oauth/github/poll":
                    self._send_json(200, poll_github_device_token(vault_inst, body["client_id"], body["device_code"]))
                    return

                if path == "/api/oauth/google/url":
                    self._send_json(200, build_google_pkce_auth_url(body.get("client_id", "")))
                    return

                if path == "/api/oauth/google/wait":
                    self._send_json(200, wait_google_pkce_callback(
                        vault_inst,
                        body["client_id"],
                        body["code_verifier"],
                        body["state"],
                        client_secret=body.get("client_secret", ""),
                    ))
                    return

                if path == "/api/platforms/secret":
                    vault_inst.set_platform_secret(body["platform"], body.get("values", {}))
                    self._send_json(200, {"ok": True, "vault": vault_inst.list_masked_summary()})
                    return

                if path == "/api/checkpoints/restore":
                    restored = db_inst.restore_file_checkpoint(body["thread_id"], body["message_id"])
                    self._send_json(200, {"ok": True, "restored_files": restored})
                    return

                if path == "/api/memories":
                    mid = db_inst.save_memory(
                        title=body["title"],
                        content=body["content"],
                        scope=body.get("scope", "global"),
                        project_name=body.get("project_name", ""),
                        mode=body.get("mode", "always"),
                    )
                    self._send_json(200, {"ok": True, "id": mid})
                    return

                if path == "/api/notes":
                    note = db_inst.upsert_note(
                        title=body["title"],
                        body=body.get("body", ""),
                        kind=body.get("kind", "note"),
                        items=body.get("items", []),
                        note_id=body.get("id"),
                    )
                    self._send_json(200, {"ok": True, "note": note})
                    return

                if path == "/api/tools/run":
                    res = agent.tools.execute(
                        name=body["tool"],
                        args=body.get("args", {}),
                        thread_id=body.get("thread_id", "manual"),
                        turn_msg_id=body.get("message_id", "manual"),
                        edited_files=[],
                        default_cwd=body.get("working_dir", ""),
                    )
                    self._send_json(200, {"ok": True, "result": res})
                    return

                if path == "/api/sync-brain":
                    rep = sync_brain(db_inst, vault_inst, import_local_tokens=bool(body.get("import_local_tokens", False)))
                    self._send_json(200, {"ok": True, "report": rep})
                    return

                if path == "/api/queue":
                    act = body.get("action", "enqueue")
                    tid = body.get("thread_id", "")
                    if act == "enqueue":
                        item = db_inst.enqueue_message(tid, body.get("prompt", ""), body.get("attachments", []))
                        self._send_json(200, {"ok": True, "item": item, "queue": db_inst.list_queue(tid)})
                    elif act == "pop":
                        item = db_inst.pop_next_queued(tid)
                        self._send_json(200, {"ok": True, "item": item, "queue": db_inst.list_queue(tid)})
                    elif act == "remove":
                        db_inst.remove_queued(body.get("id", ""))
                        self._send_json(200, {"ok": True, "queue": db_inst.list_queue(tid)})
                    elif act == "clear":
                        db_inst.clear_queue(tid)
                        self._send_json(200, {"ok": True, "queue": []})
                    else:
                        self._send_json(400, {"ok": False, "error": f"Unknown queue action: {act}"})
                    return

                if path == "/api/mcp":
                    act = body.get("action", "toggle")
                    sid = body.get("server_id", "")
                    if act == "toggle":
                        db_inst.toggle_mcp_server(sid, bool(body.get("enabled", True)))
                    elif act == "token":
                        tv = str(body.get("token", "")).strip()
                        if tv:
                            vault_inst.set_platform_secret(f"mcp:{sid}", {"token": tv})
                        else:
                            vault_inst.clear_platform_secret(f"mcp:{sid}", "token")
                            db_inst.set_setting(f"mcp_probed:{sid}", "")
                    elif act == "disconnect":
                        db_inst.disconnect_mcp_server(sid, vault=vault_inst)
                    elif act == "clone":
                        db_inst.clone_mcp_server(sid, str(body.get("label") or ""))
                    elif act == "register":
                        new_id = db_inst.register_mcp_server(
                            sid or f"custom_{int(time.time())}",
                            body["name"],
                            body.get("transport", "http"),
                            body["command_or_url"],
                            env={"auth_type": "oauth_or_token", "oauth_url": body.get("oauth_url", "")},
                            allow_unique=True,
                        )
                        if str(body.get("token") or "").strip():
                            vault_inst.set_platform_secret(f"mcp:{new_id}", {"token": str(body["token"]).strip()})
                    self._send_json(200, {"ok": True, "mcp_servers": _enriched_mcp_list(db_inst, vault_inst)})
                    return

                if path == "/api/skills-catalog/activate":
                    iid = str(body.get("item_id") or body.get("id") or "").strip()
                    kind_v = str(body.get("kind") or "")
                    det = load_skill_plugin_detail(iid, kind=kind_v)
                    if not det.get("ok"):
                        self._send_json(404, det)
                        return
                    ent = det.get("entry") or {}
                    sname = str(ent.get("n") or iid)
                    sdesc = f"[{ent.get('s', 'catalog')}] {ent.get('d', '')}"[:240]
                    sinst = (
                        f"Catalog {ent.get('k', 'skill')} '{sname}' ({ent.get('s', '')}). "
                        + (f"Path: {det['resolved_path']}. " if det.get("resolved_path") else "")
                        + (f"Scripts: {', '.join(det['scripts'])}. " if det.get("scripts") else "")
                        + str(det.get("content") or ent.get("d") or "")[:900]
                    )
                    sk = db_inst.save_skill(sname, sdesc, sinst)
                    self._send_json(200, {"ok": True, "skill": sk, "skills": db_inst.list_skills(), "detail": det})
                    return

                if path == "/api/cloud-sync":
                    act = str(body.get("action") or "login").strip().lower()
                    if act == "login":
                        res = cloud_login_and_sync(
                            db_inst,
                            vault_inst,
                            str(body.get("email") or ""),
                            str(body.get("password") or ""),
                            str(body.get("display_name") or ""),
                        )
                    else:
                        res = cloud_sync_now(db_inst, vault_inst, op=act)
                    self._send_json(200, res)
                    return

                if path == "/api/accounts":
                    act = body.get("action", "upsert")
                    if act == "switch":
                        ac = db_inst.switch_saved_account(body["account_id"])
                        self._send_json(200, {"ok": bool(ac), "account": ac, "accounts": db_inst.list_saved_accounts()})
                    elif act == "sign_out":
                        db_inst.sign_out_saved_account(body.get("provider", "google"))
                        self._send_json(200, {"ok": True, "accounts": db_inst.list_saved_accounts()})
                    elif act == "delete":
                        db_inst.delete_saved_account(body["account_id"])
                        self._send_json(200, {"ok": True, "accounts": db_inst.list_saved_accounts()})
                    else:
                        ac = db_inst.upsert_saved_account(
                            email=body["email"],
                            name=body.get("name", ""),
                            provider=body.get("provider", "google"),
                            plan_label=body.get("plan_label", "Standard"),
                            secret_ref=body.get("secret_ref", ""),
                            activate=bool(body.get("activate", True)),
                        )
                        self._send_json(200, {"ok": True, "account": ac, "accounts": db_inst.list_saved_accounts()})
                    return

                if path == "/api/cli/check-update":
                    agy_bin = _find_agy_bin()
                    if not agy_bin:
                        self._send_json(200, {"ok": False, "error": "agy binary not installed in ~/.local/bin or PATH"})
                        return
                    p = subprocess.run([agy_bin, "update"], capture_output=True, text=True, timeout=30)
                    self._send_json(200, {"ok": p.returncode == 0, "output": ((p.stdout or "") + "\n" + (p.stderr or "")).strip()[:2000]})
                    return

                if path == "/api/cli/run":
                    cli_name = str(body.get("cli", "agy")).strip()
                    raw_args = body.get("args", ["--version"])
                    cli_args = [str(a) for a in raw_args] if isinstance(raw_args, list) else str(raw_args).split()
                    if cli_name == "install_agy":
                        cmd_res = agent.tools.tasks.run("curl -fSL --connect-timeout 20 --max-time 600 https://antigravity.google/cli/install.sh | bash", timeout_sec=600)
                        self._send_json(200, {**cmd_res, "output": (cmd_res.get("stdout", "") + "\n" + cmd_res.get("stderr", "")).strip()})
                        return
                    bin_path = _find_agy_bin() if cli_name == "agy" else (shutil.which(cli_name) or "")
                    if not bin_path:
                        self._send_json(200, {"ok": False, "exit_code": 127, "error": f"{cli_name} binary not found in PATH or ~/.local/bin"})
                        return
                    if bool(body.get("background", False)):
                        proc = subprocess.Popen([bin_path, *cli_args], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                        self._send_json(200, {"ok": True, "background": True, "pid": proc.pid, "bin": bin_path, "output": f"Started {cli_name} (PID {proc.pid}) in terminal."})
                        return
                    p = subprocess.run([bin_path, *cli_args], capture_output=True, text=True, timeout=min(90, int(body.get("timeout_sec") or 30)))
                    out = ((p.stdout or "") + "\n" + (p.stderr or "")).strip()[:4000]
                    self._send_json(200, {"ok": p.returncode == 0, "exit_code": p.returncode, "bin": bin_path, "output": out})
                    return

                if path == "/api/agy/login":
                    add_f = bool(body.get("add_account") if "add_account" in body else body.get("add", False))
                    self._send_json(200, agent.agy.start_login(add_account=add_f))
                    return
                if path == "/api/agy/login/code":
                    self._send_json(200, agent.agy.submit_login_code(str(body.get("code") or "")))
                    return
                if path == "/api/agy/account/snapshot":
                    self._send_json(200, agent.agy.snapshot_account(str(body.get("label") or "")))
                    return
                if path == "/api/agy/account/switch":
                    self._send_json(200, agent.agy.switch_account(str(body.get("email") or body.get("id") or "")))
                    return
                if path == "/api/agy/account/delete":
                    self._send_json(200, agent.agy.delete_account(str(body.get("email") or body.get("id") or "")))
                    return
                if path == "/api/agy/run":
                    extra_mcps = body.get("mcp_sync_entries") if isinstance(body.get("mcp_sync_entries"), list) else None
                    srv_port = int(self.server.server_address[1]) if hasattr(self.server, "server_address") else 18765
                    agent.agy.sync_mcp_config(db=db_inst, vault=vault_inst, extra_mcps=extra_mcps or agent._collect_agy_sync_mcps(), bridge_url=f"http://127.0.0.1:{srv_port}/mcp")
                    self._send_json(200, agent.agy.start_job(
                        prompt=str(body.get("prompt") or ""),
                        cwd=str(body.get("cwd") or ""),
                        model=str(body.get("model") or ""),
                        effort=str(body.get("effort") or ""),
                        conversation_id=str(body.get("conversation_id") or ""),
                        extra_mcps=extra_mcps,
                    ))
                    return
                if path == "/api/agy/sync-mcp":
                    extra_mcps = body.get("mcp_sync_entries") if isinstance(body.get("mcp_sync_entries"), list) else None
                    srv_port = int(self.server.server_address[1]) if hasattr(self.server, "server_address") else 18765
                    paths_w = agent.agy.sync_mcp_config(db=db_inst, vault=vault_inst, extra_mcps=extra_mcps or agent._collect_agy_sync_mcps(), bridge_url=f"http://127.0.0.1:{srv_port}/mcp")
                    self._send_json(200, {"ok": True, "synced": paths_w})
                    return
                if path == "/mcp":
                    rpc_id = body.get("id")
                    meth = str(body.get("method") or "")
                    params = body.get("params") if isinstance(body.get("params"), dict) else {}
                    if meth == "initialize":
                        self._send_json(200, {
                            "jsonrpc": "2.0",
                            "id": rpc_id,
                            "result": {
                                "protocolVersion": "2024-11-05",
                                "capabilities": {"tools": {"listChanged": True}},
                                "serverInfo": {"name": "jarvis_os", "version": __version__},
                            },
                        })
                        return
                    if meth == "notifications/initialized":
                        self._send_json(200, {"jsonrpc": "2.0", "id": rpc_id, "result": {}})
                        return
                    if meth == "tools/list":
                        mcp_tools = [
                            {"name": "jarvis_mcp_search", "description": "Search ALL 11,044+ JarvisOS MCP servers (incl. Ootto, Meta, IG, FB, Monetag, fal, Canva, GitHub, Vercel).", "inputSchema": {"type": "object", "properties": {"query": {"type": "string"}}, "required": ["query"]}},
                            {"name": "jarvis_mcp_call", "description": "Invoke ANY MCP server by ID or name (disabled MCPs auto-enable cleanly on demand!).", "inputSchema": {"type": "object", "properties": {"server_id": {"type": "string"}, "method": {"type": "string"}, "tool_name": {"type": "string"}, "arguments": {"type": "object"}}, "required": ["server_id"]}},
                            {"name": "jarvis_use_skill_plugin", "description": "Search, auto-match, load & activate ANY of 14,020+ Awesome Skills, Plugins & Agents (incl. OpenMontage, artemnovitckii/claude-animation-skills Three.js 3D/2D reels, Monetag SDK, ECC, OpenClaw).", "inputSchema": {"type": "object", "properties": {"op": {"type": "string"}, "query": {"type": "string"}, "item_id": {"type": "string"}, "kind": {"type": "string"}, "limit": {"type": "integer"}}, "required": ["op"]}},
                            {"name": "jarvis_create_video", "description": "Generate crisp Three.js 3D Hybrid (`threejs_3d`), @remotion/three (`remotion_three`), 2D motion-graphics (`html_motion`), documentary or AI video MP4 in ~/media_vault and return playable path.", "inputSchema": {"type": "object", "properties": {"prompt": {"type": "string"}, "reference_url": {"type": "string"}, "video_engine": {"type": "string"}, "voice_persona": {"type": "string"}, "scenes": {"type": "array", "items": {"type": "object"}}, "custom_html": {"type": "string"}, "duration_sec": {"type": "integer"}, "aspect": {"type": "integer"}, "count": {"type": "integer"}, "schedule_daily": {"type": "boolean"}}, "required": ["prompt"]}},
                            {"name": "jarvis_ffmpeg_video", "description": "Local zero-API FFmpeg + @remotion/three Reel toolkit (probe, crop_vertical, trim, concat, xfade_merge, reel_from_slides, burn_captions, normalize_audio, extract_frames, remotion_three_init, remotion_three_render).", "inputSchema": {"type": "object", "properties": {"op": {"type": "string"}, "input_path": {"type": "string"}, "inputs": {"type": "array", "items": {"type": "string"}}, "output_path": {"type": "string"}, "prompt": {"type": "string"}, "narration": {"type": "string"}, "transition": {"type": "string"}, "aspect": {"type": "integer"}, "duration_sec": {"type": "number"}}, "required": ["op"]}},
                            {"name": "jarvis_spawn_swarm", "description": "Run up to 10 AI agents in parallel for a single task and merge results.", "inputSchema": {"type": "object", "properties": {"task": {"type": "string"}, "count": {"type": "integer"}, "roles": {"type": "array", "items": {"type": "string"}}}, "required": ["task"]}},
                            {"name": "jarvis_social_campaign", "description": "Run Instagram (instagrapi) & YouTube daily campaign/uploads.", "inputSchema": {"type": "object", "properties": {"op": {"type": "string"}, "topic": {"type": "string"}, "count": {"type": "integer"}, "platforms": {"type": "string"}}, "required": ["op"]}},
                            {"name": "jarvis_platform_action", "description": "Call GitHub, Vercel, or Monetag SSP Publisher API v5 using Vault credentials.", "inputSchema": {"type": "object", "properties": {"platform": {"type": "string"}, "endpoint": {"type": "string"}, "method": {"type": "string"}}, "required": ["platform", "endpoint"]}},
                            {"name": "jarvis_remove_watermark", "description": "Detect and remove any watermark/logo (HeyGen, InVideo, Runway, Kling, Luma, etc.) from a video URL or local MP4.", "inputSchema": {"type": "object", "properties": {"video_path_or_url": {"type": "string"}, "company": {"type": "string"}, "regions": {"type": "string"}}, "required": ["video_path_or_url"]}},
                        ]
                        self._send_json(200, {"jsonrpc": "2.0", "id": rpc_id, "result": {"tools": mcp_tools}})
                        return
                    if meth == "tools/call":
                        t_name = str(params.get("name") or "")
                        t_args = params.get("arguments") if isinstance(params.get("arguments"), dict) else {}
                        mapped_tool = {
                            "jarvis_mcp_search": "mcp_call",
                            "jarvis_mcp_call": "mcp_call",
                            "jarvis_use_skill_plugin": "use_skill_plugin",
                            "jarvis_create_video": "create_video",
                            "jarvis_ffmpeg_video": "ffmpeg_video",
                            "jarvis_spawn_swarm": "spawn_swarm",
                            "jarvis_social_campaign": "social_campaign",
                            "jarvis_platform_action": "platform_action",
                            "jarvis_remove_watermark": "remove_video_watermark",
                        }.get(t_name, t_name)
                        if t_name == "jarvis_mcp_search":
                            t_args = {"server_id": "search", "method": "search", "tool_name": str(t_args.get("query") or "")}
                        t_res = agent.tools.execute(mapped_tool, t_args, thread_id="mcp", turn_msg_id="mcp", edited_files=[])
                        self._send_json(200, {
                            "jsonrpc": "2.0",
                            "id": rpc_id,
                            "result": {"content": [{"type": "text", "text": json.dumps(t_res, ensure_ascii=False)}], "structuredContent": t_res},
                        })
                        return
                    self._send_json(200, {"jsonrpc": "2.0", "id": rpc_id, "error": {"code": -32601, "message": f"Unsupported MCP method: {meth}"}})
                    return
                if path == "/api/agy/stop":
                    self._send_json(200, agent.agy.stop_job(str(body.get("job_id") or body.get("id") or "")))
                    return

                if path == "/api/antigem/import":
                    cid = str(body.get("id") or body.get("chat_id") or "")
                    max_m = int(body.get("max_messages") or 120)
                    self._send_json(200, export_antigem_chat(chat_id=cid, max_messages=max_m))
                    return

                if path == "/api/pty/start":
                    res = pty_mgr.start(
                        cwd=str(body.get("cwd") or ""),
                        rows=int(body.get("rows") or 32),
                        cols=int(body.get("cols") or 80),
                    )
                    self._send_json(200, res)
                    return

                if path == "/api/pty/io":
                    res = pty_mgr.io(str(body.get("session_id", "")), str(body.get("input", "")))
                    if res is None:
                        self._send_json(404, {"ok": False, "error": "Unknown PTY session"})
                    else:
                        self._send_json(200, res)
                    return

                if path == "/api/pty/resize":
                    ok_r = pty_mgr.resize(str(body.get("session_id", "")), int(body.get("rows") or 32), int(body.get("cols") or 80))
                    self._send_json(200, {"ok": ok_r})
                    return

                if path == "/api/pty/close":
                    pty_mgr.close(str(body.get("session_id", "")))
                    self._send_json(200, {"ok": True})
                    return

                if path == "/api/backup":
                    target = export_backup_archive(db_inst, vault_inst, body.get("dest_dir", str(Path.home() / ".jarvis-os" / "backups")))
                    self._send_json(200, {"ok": True, "path": str(target)})
                    return

                self._send_json(404, {"ok": False, "error": f"Unknown endpoint: {path}"})
            except Exception as exc:
                self._send_json(500, {"ok": False, "error": str(exc)})

        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

    srv = ThreadedHTTPServer((host, port), Handler)
    srv.pty_mgr = pty_mgr
    srv.agent = agent
    return srv


def serve_forever(host: str = "127.0.0.1", port: int = 18765) -> None:
    is_ag = _is_antigem_home()
    is_tmx = "com.termux" in str(Path.home())
    bdir = Path.home() / ".jarvis-bridge"
    bdir.mkdir(parents=True, exist_ok=True)
    lock_fh = None
    try:
        import fcntl
        lock_fh = open(bdir / "bridge.lock", "w", encoding="utf-8")
        fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        lock_fh.write(str(os.getpid()))
        lock_fh.flush()
    except OSError:
        uf = bdir / "url"
        existing = uf.read_text(encoding="utf-8", errors="ignore").strip() if uf.is_file() else ""
        if existing:
            try:
                urllib.request.urlopen(existing + "/api/health", timeout=1.0).close()
                print(f"JarvisOS Bridge already active at {existing}")
                return
            except Exception:
                pass
    except Exception:
        pass

    if is_ag:
        cands = [18795, 18796, 18797, 18798, 18799]
    elif is_tmx:
        base_cands = [18775, 18776, 18777, 18778, 18779, 18765, 18766, 18767, 18768, 18769]
        cands = ([port] + [c for c in base_cands if c != port]) if port and port != 18765 else base_cands
    else:
        cands = [port, 18765, 18766, 18767, 18768, 18775, 18776]

    srv = None
    chosen = cands[0]
    for cand in cands:
        try:
            srv = create_server(host=host, port=cand)
            chosen = cand
            break
        except OSError:
            continue
    if srv is None:
        raise RuntimeError("No free localhost bridge port")
    url = f"http://{host}:{chosen}"
    try:
        (bdir / "url").write_text(url, encoding="utf-8")
        (bdir / "bridge.pid").write_text(str(os.getpid()), encoding="utf-8")
        if is_ag:
            dl_ag = Path("/sdcard/Download/.jarvis-antigem-bridge-url")
            if dl_ag.parent.is_dir():
                dl_ag.write_text(url, encoding="utf-8")
        else:
            dl = Path("/sdcard/Download/.jarvis-bridge-url")
            dl_tmx = Path("/sdcard/Download/.jarvis-termux-bridge-url")
            if dl.parent.is_dir():
                dl.write_text(url, encoding="utf-8")
                if is_tmx:
                    dl_tmx.write_text(url, encoding="utf-8")
            srv.agent.agy.sync_mcp_config(db=srv.agent.db, vault=srv.agent.vault, extra_mcps=srv.agent._collect_agy_sync_mcps(), bridge_url=f"{url}/mcp")
    except Exception:
        pass
    print(f"JarvisOS Bridge Server listening on {url}")
    social_stop = threading.Event()

    def _social_daemon_loop() -> None:
        from .tools import execute_social_post_safe
        while not social_stop.wait(45):
            try:
                if db_inst.get_setting("social_schedule_enabled", "0") != "1":
                    continue
                t_due = time.localtime(time.time() + 120)
                due = db_inst.get_due_social_posts(time.strftime("%Y-%m-%d", t_due), time.strftime("%H:%M", t_due))
                for it in due:
                    pid = str(it.get("id") or "")
                    if pid:
                        execute_social_post_safe(db_inst, vault_inst, pid, allow_retry_failed=False)
                if due:
                    db_inst.set_setting("last_social_run_date", time.strftime("%Y-%m-%d", t_due))
            except Exception:
                pass

    threading.Thread(target=_social_daemon_loop, daemon=True, name="jarvis-server-social").start()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        social_stop.set()
        srv.pty_mgr.close_all()
        srv.server_close()
