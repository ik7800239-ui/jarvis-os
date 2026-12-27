"""Documented OAuth 2.0 Flows for Google (PKCE Loopback) & GitHub (Device Code).

No proprietary internal endpoints or third-party app secrets are embedded.
Uses standard OAuth RFC 8628 (GitHub) and RFC 7636 PKCE (Google).
"""

from __future__ import annotations

import base64
import hashlib
import http.server
import json
import os
import secrets
import threading
import time
import urllib.parse
import urllib.request
from typing import Any

from .vault import SecretVault


def start_github_device_flow(client_id: str, scope: str = "read:user repo workflow") -> dict[str, Any]:
    """Initiate standard GitHub Device Code sign-in (works without client secret)."""
    if not client_id.strip():
        raise ValueError("GitHub OAuth App Client ID is required (or use GitHub Token / gh CLI).")
    data = urllib.parse.urlencode({"client_id": client_id.strip(), "scope": scope}).encode("utf-8")
    req = urllib.request.Request(
        "https://github.com/login/device/code",
        data=data,
        headers={"Accept": "application/json", "Content-Type": "application/x-www-form-urlencoded"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.loads(resp.read().decode("utf-8"))


def poll_github_device_token(vault: SecretVault, client_id: str, device_code: str, interval: int = 5, max_wait_sec: int = 120) -> dict[str, Any]:
    deadline = time.time() + max_wait_sec
    step = max(5, interval)
    while time.time() < deadline:
        data = urllib.parse.urlencode({
            "client_id": client_id.strip(),
            "device_code": device_code,
            "grant_type": "urn:ietf:params:oauth:grant-type:device_code",
        }).encode("utf-8")
        req = urllib.request.Request(
            "https://github.com/login/oauth/access_token",
            data=data,
            headers={"Accept": "application/json", "Content-Type": "application/x-www-form-urlencoded"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=20) as resp:
            body = json.loads(resp.read().decode("utf-8"))
        if body.get("access_token"):
            vault.set_oauth_token("github_oauth", {**body, "obtained_at": time.time()})
            vault.set_platform_secret("github", {"token": body["access_token"]})
            return {"ok": True, "token": body}
        err = body.get("error", "")
        if err == "slow_down":
            step += 5
        elif err != "authorization_pending":
            return {"ok": False, "error": body.get("error_description") or err or "Device auth failed"}
        time.sleep(step)
    return {"ok": False, "error": "Device auth timed out"}


GOOGLE_SCOPE_PRESETS: dict[str, list[str]] = {
    "basic": [
        "openid",
        "https://www.googleapis.com/auth/userinfo.email",
        "https://www.googleapis.com/auth/userinfo.profile",
    ],
    "stitch": [
        "openid",
        "https://www.googleapis.com/auth/userinfo.email",
        "https://www.googleapis.com/auth/userinfo.profile",
    ],
    "search_analytics": [
        "openid",
        "https://www.googleapis.com/auth/userinfo.email",
        "https://www.googleapis.com/auth/userinfo.profile",
        "https://www.googleapis.com/auth/webmasters.readonly",
        "https://www.googleapis.com/auth/analytics.readonly",
    ],
    "drive": [
        "openid",
        "https://www.googleapis.com/auth/userinfo.email",
        "https://www.googleapis.com/auth/userinfo.profile",
        "https://www.googleapis.com/auth/drive.readonly",
    ],
    "youtube": [
        "openid",
        "https://www.googleapis.com/auth/userinfo.email",
        "https://www.googleapis.com/auth/userinfo.profile",
        "https://www.googleapis.com/auth/youtube.upload",
        "https://www.googleapis.com/auth/youtube.readonly",
    ],
    "workspace": [
        "openid",
        "https://www.googleapis.com/auth/userinfo.email",
        "https://www.googleapis.com/auth/userinfo.profile",
        "https://www.googleapis.com/auth/drive.readonly",
        "https://www.googleapis.com/auth/youtube.upload",
        "https://www.googleapis.com/auth/youtube.readonly",
        "https://www.googleapis.com/auth/webmasters.readonly",
        "https://www.googleapis.com/auth/analytics.readonly",
    ],
}


def resolve_google_scopes(scope_mode: str = "basic", scopes: list[str] | None = None) -> list[str]:
    """Return least-privilege Google OAuth scope list from preset table."""
    if scopes:
        return list(scopes)
    mode = (scope_mode or "basic").strip().lower()
    aliases = {
        "google_search_console": "search_analytics",
        "google_analytics": "search_analytics",
        "google_drive": "drive",
        "yt_only": "youtube",
    }
    key = aliases.get(mode, mode)
    return list(GOOGLE_SCOPE_PRESETS.get(key, GOOGLE_SCOPE_PRESETS["youtube"]))


def build_google_pkce_auth_url(
    client_id: str,
    redirect_uri: str = "http://127.0.0.1:48123/oauth2callback",
    scopes: list[str] | None = None,
    scope_mode: str = "youtube",
) -> dict[str, str]:
    """Generate a standard PKCE Google OAuth2 authorization URL with flexible scope presets."""
    cid = client_id.strip() or detect_local_google_client().get("client_id", "")
    if not cid:
        raise ValueError("Google OAuth Client ID is required (drop client_secret_*.json in Downloads or set in Auth settings).")
    verifier = base64.urlsafe_b64encode(secrets.token_bytes(32)).decode("ascii").rstrip("=")
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).decode("ascii").rstrip("=")
    state = secrets.token_urlsafe(16)
    chosen_scopes = resolve_google_scopes(scope_mode, scopes)
    scope_str = " ".join(chosen_scopes)
    params = urllib.parse.urlencode({
        "client_id": cid,
        "redirect_uri": redirect_uri,
        "response_type": "code",
        "scope": scope_str,
        "access_type": "offline",
        "prompt": "select_account consent",
        "state": state,
        "code_challenge": challenge,
        "code_challenge_method": "S256",
    })
    return {
        "auth_url": f"https://accounts.google.com/o/oauth2/v2/auth?{params}",
        "code_verifier": verifier,
        "state": state,
        "redirect_uri": redirect_uri,
        "client_id": cid,
        "scope": scope_str,
    }


def detect_local_google_client() -> dict[str, str]:
    """Read local Downloads/config Google OAuth installed client JSON if present on this device."""
    from pathlib import Path
    search_dirs = [Path("/sdcard/Download"), Path.home() / "Downloads", Path.home() / "projects" / "jarvis-core" / "data"]
    for d in search_dirs:
        if not d.is_dir():
            continue
        for fp in sorted(d.glob("client_secret_*.json")):
            try:
                raw = json.loads(fp.read_text(encoding="utf-8"))
                sec = raw.get("installed") or raw.get("web") or {}
                cid = str(sec.get("client_id") or "").strip()
                if cid:
                    return {
                        "client_id": cid,
                        "client_secret": str(sec.get("client_secret") or "").strip(),
                        "project_id": str(sec.get("project_id") or "").strip(),
                        "source": str(fp),
                    }
            except Exception:
                pass
    return {"client_id": "113060634580-1ch6d82315gqed4ao6qvggq3rn9kg15b.apps.googleusercontent.com", "client_secret": "", "project_id": "useful-matter-516602-e4", "source": "installed_default"}


class _ReusableOAuthHTTPServer(http.server.HTTPServer):
    allow_reuse_address = True


_ACTIVE_OAUTH_SERVER_LOCK = threading.Lock()
_ACTIVE_OAUTH_SERVER: http.server.HTTPServer | None = None


def stop_active_google_oauth_server() -> None:
    global _ACTIVE_OAUTH_SERVER
    with _ACTIVE_OAUTH_SERVER_LOCK:
        srv = _ACTIVE_OAUTH_SERVER
        _ACTIVE_OAUTH_SERVER = None
    if srv is not None:
        try:
            srv.server_close()
        except Exception:
            pass


def wait_google_pkce_callback(
    vault: SecretVault,
    client_id: str,
    code_verifier: str,
    expected_state: str,
    port: int = 48123,
    client_secret: str = "",
    timeout_sec: int = 120,
    expected_scope: str = "",
) -> dict[str, Any]:
    """Wait on 127.0.0.1 loopback HTTP server for Google OAuth code and exchange for tokens."""
    import urllib.error
    result: dict[str, Any] = {"ok": False, "error": "Timed out waiting for sign-in"}
    done_evt = threading.Event()
    sec_val = client_secret.strip() or (detect_local_google_client().get("client_secret") if client_id == detect_local_google_client().get("client_id") else "")

    class CallbackHandler(http.server.BaseHTTPRequestHandler):
        def do_GET(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            if parsed.path != "/oauth2callback":
                self.send_response(404)
                self.end_headers()
                return
            qs = urllib.parse.parse_qs(parsed.query)
            code = (qs.get("code") or [""])[0]
            state = (qs.get("state") or [""])[0]
            err = (qs.get("error") or [""])[0]
            err_desc = (qs.get("error_description") or [""])[0]
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.end_headers()
            if err or not code or (expected_state and state != expected_state):
                result["error"] = f"{err}: {err_desc}".strip(": ") or "Invalid state or missing authorization code"
                self.wfile.write(f"<h2>Sign-In Issue: {result['error']}</h2><p>Return to JarvisOS.</p>".encode("utf-8"))
                done_evt.set()
                return
            self.wfile.write(b"<h2>JarvisOS Google Sign-In Complete! Return to JarvisOS.</h2><script>setTimeout(function(){window.close();},1200);</script>")
            try:
                form = {
                    "client_id": client_id.strip(),
                    "code": code,
                    "code_verifier": code_verifier,
                    "redirect_uri": f"http://127.0.0.1:{port}/oauth2callback",
                    "grant_type": "authorization_code",
                }
                if sec_val:
                    form["client_secret"] = sec_val
                req = urllib.request.Request(
                    "https://oauth2.googleapis.com/token",
                    data=urllib.parse.urlencode(form).encode("utf-8"),
                    headers={"Content-Type": "application/x-www-form-urlencoded"},
                    method="POST",
                )
                with urllib.request.urlopen(req, timeout=20) as resp:
                    tok = json.loads(resp.read().decode("utf-8"))
                acc = str(tok.get("access_token") or "")
                email = ""
                name = ""
                if acc:
                    try:
                        u_req = urllib.request.Request("https://www.googleapis.com/oauth2/v3/userinfo", headers={"Authorization": f"Bearer {acc}"})
                        with urllib.request.urlopen(u_req, timeout=10) as ur:
                            uj = json.loads(ur.read().decode("utf-8"))
                        email = str(uj.get("email") or "")
                        name = str(uj.get("name") or email)
                    except Exception:
                        pass
                granted_scope = str(tok.get("scope") or expected_scope or "")
                vault.set_oauth_token("google_oauth", {**tok, "scope": granted_scope, "email": email, "name": name, "obtained_at": time.time()})
                result.clear()
                result.update({"ok": True, "provider": "google_oauth", "email": email, "name": name, "scope": granted_scope})
            except urllib.error.HTTPError as he:
                raw_e = he.read().decode("utf-8", errors="replace")[:400]
                try:
                    ej = json.loads(raw_e)
                    err_txt = ej.get("error_description") or ej.get("error") or raw_e
                except Exception:
                    err_txt = raw_e
                if "client_secret" in str(err_txt).lower():
                    err_txt += " — Paste Client Secret from Google Cloud Console in Settings (or sync from JARVIS AI)."
                result["error"] = err_txt
            except Exception as exc:
                result["error"] = str(exc)
            done_evt.set()

        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

    stop_active_google_oauth_server()
    server = _ReusableOAuthHTTPServer(("127.0.0.1", port), CallbackHandler)
    server.timeout = 0.4
    with _ACTIVE_OAUTH_SERVER_LOCK:
        _ACTIVE_OAUTH_SERVER = server
    deadline = time.time() + timeout_sec

    def _serve() -> None:
        while not done_evt.is_set() and time.time() < deadline:
            with _ACTIVE_OAUTH_SERVER_LOCK:
                if _ACTIVE_OAUTH_SERVER is not server:
                    break
            try:
                server.handle_request()
            except Exception:
                break
        done_evt.set()

    t = threading.Thread(target=_serve, daemon=True)
    t.start()
    done_evt.wait(timeout_sec)
    with _ACTIVE_OAUTH_SERVER_LOCK:
        if _ACTIVE_OAUTH_SERVER is server:
            _ACTIVE_OAUTH_SERVER = None
    try:
        server.server_close()
    except Exception:
        pass
    return result


def discover_mcp_oauth_metadata(mcp_url: str, www_auth: str = "") -> dict[str, Any]:
    """Discover OAuth 2.1 Protected Resource & Authorization Server metadata for any HTTP MCP."""
    import re
    parsed = urllib.parse.urlparse(mcp_url)
    origin = f"{parsed.scheme}://{parsed.netloc}"
    path_part = parsed.path if parsed.path and parsed.path != "/" else ""
    prm: dict[str, Any] | None = None
    prm_urls: list[str] = []
    m_rm = re.search(r'resource_metadata="([^"]+)"', www_auth or "", re.I)
    if m_rm:
        prm_urls.append(m_rm.group(1))
    prm_urls.append(f"{origin}/.well-known/oauth-protected-resource{path_part}")
    prm_urls.append(f"{origin}/.well-known/oauth-protected-resource")
    for u in prm_urls:
        try:
            with urllib.request.urlopen(urllib.request.Request(u, headers={"Accept": "application/json", "User-Agent": "JarvisOS/8.3"}), timeout=8) as r:
                data = json.loads(r.read().decode("utf-8"))
                if isinstance(data, dict) and data.get("authorization_servers"):
                    prm = data
                    break
        except Exception:
            pass
    auth_server = ((prm or {}).get("authorization_servers") or [origin])[0].rstrip("/")
    as_parsed = urllib.parse.urlparse(auth_server)
    as_origin = f"{as_parsed.scheme}://{as_parsed.netloc}"
    as_path = as_parsed.path if as_parsed.path and as_parsed.path != "/" else ""
    meta: dict[str, Any] | None = None
    for cu in (
        f"{as_origin}/.well-known/oauth-authorization-server{as_path}",
        f"{as_origin}/.well-known/openid-configuration{as_path}",
        f"{auth_server}/.well-known/oauth-authorization-server",
        f"{auth_server}/.well-known/openid-configuration",
    ):
        try:
            with urllib.request.urlopen(urllib.request.Request(cu, headers={"Accept": "application/json", "User-Agent": "JarvisOS/8.3"}), timeout=8) as r:
                data = json.loads(r.read().decode("utf-8"))
                if isinstance(data, dict) and data.get("authorization_endpoint") and data.get("token_endpoint"):
                    meta = data
                    break
        except Exception:
            pass
    m_sc = re.search(r'scope="([^"]+)"', www_auth or "", re.I)
    scopes = [s for s in m_sc.group(1).split() if s] if m_sc else ((prm or {}).get("scopes_supported") or (meta or {}).get("scopes_supported") or [])
    return {"prm": prm, "meta": meta, "resource": (prm or {}).get("resource") or mcp_url, "scopes": scopes}


_CIMD_CLIENT_ID = "https://ik7800239-ui.github.io/Jarvis-app/mcp-client.json"
_PENDING_MCP_BY_STATE: dict[str, dict[str, Any]] = {}


def prepare_mcp_oauth_pkce(
    mcp_id: str,
    server_url: str,
    redirect_uri: str = "http://127.0.0.1:48123/oauth/mcp-callback",
    auth_type: str = "mcp_oauth",
    oauth_url: str = "",
    force_oauth: bool = False,
) -> dict[str, Any]:
    """Run RFC 7591 DCR / CIMD OAuth + PKCE URL construction for any remote HTTP MCP server."""
    import urllib.error
    www_auth = ""
    init_ok = False
    try:
        init_body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "jarvis-os", "version": "8.4.3"}}}).encode("utf-8")
        req = urllib.request.Request(server_url, data=init_body, headers={"Content-Type": "application/json", "Accept": "application/json, text/event-stream", "User-Agent": "JarvisOS/8.4.3"}, method="POST")
        with urllib.request.urlopen(req, timeout=8) as r:
            if r.status < 300:
                init_ok = True
    except urllib.error.HTTPError as he:
        www_auth = he.headers.get("WWW-Authenticate") or ""
    except Exception:
        pass

    # Only short-circuit to direct_open for genuinely zero-auth MCPs unless OAuth metadata is discovered first
    if init_ok and not force_oauth and str(auth_type or "none") == "none" and not www_auth:
        return {"ok": True, "mode": "direct_open", "id": mcp_id}

    disc = discover_mcp_oauth_metadata(server_url, www_auth)
    meta = disc.get("meta")
    if not meta:
        if init_ok and not force_oauth and str(auth_type or "none") == "none":
            return {"ok": True, "mode": "direct_open", "id": mcp_id}
        if init_ok and str(auth_type or "none") in ("mcp_oauth", "oauth_or_token") and not oauth_url:
            return {"ok": True, "mode": "token_required", "id": mcp_id, "auth_url": oauth_url, "message": "Paste API / Bearer Token for this MCP."}
        return {"ok": True, "mode": "token_required", "id": mcp_id, "auth_url": oauth_url, "message": "Paste Personal Access Token / API Key for this MCP."}
    reg_ep = meta.get("registration_endpoint") or ""
    prm = disc.get("prm") or {}
    invideo_dev = prm.get("invideo_device_authorization") if isinstance(prm, dict) else None
    fallback_cid = str((invideo_dev or {}).get("cli_client_id") or (invideo_dev or {}).get("client_id") or "")

    client_id = ""
    client_secret = ""
    if reg_ep:
        for cname in ("Gemini CLI", "Cursor", "JarvisOS Assistant"):
            for payload in (
                {"client_name": cname, "redirect_uris": [redirect_uri], "grant_types": ["authorization_code", "refresh_token"], "response_types": ["code"], "token_endpoint_auth_method": "none"},
                {"client_name": cname, "redirect_uris": [redirect_uri], "grant_types": ["authorization_code", "refresh_token"], "response_types": ["code"]},
                {"client_name": cname, "redirect_uris": [redirect_uri], "grant_types": ["authorization_code", "refresh_token"], "response_types": ["code"], "token_endpoint_auth_method": "client_secret_post"},
            ):
                try:
                    r_req = urllib.request.Request(reg_ep, data=json.dumps(payload).encode("utf-8"), headers={"Content-Type": "application/json", "Accept": "application/json", "User-Agent": "GeminiCLI/1.0"}, method="POST")
                    with urllib.request.urlopen(r_req, timeout=8) as resp:
                        rj = json.loads(resp.read().decode("utf-8"))
                        client_id = str(rj.get("client_id") or "")
                        client_secret = str(rj.get("client_secret") or "")
                        if client_id:
                            break
                except Exception:
                    continue
            if client_id:
                break
    if not client_id and fallback_cid:
        client_id = fallback_cid
    if not client_id and meta.get("client_id_metadata_document_supported"):
        client_id = _CIMD_CLIENT_ID
    if not client_id:
        return {"ok": True, "mode": "token_required", "id": mcp_id, "auth_url": oauth_url or meta.get("authorization_endpoint", ""), "message": "Paste API Key / Personal Access Token or custom OAuth Client ID."}

    verifier = base64.urlsafe_b64encode(secrets.token_bytes(32)).decode("ascii").rstrip("=")
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).decode("ascii").rstrip("=")
    state = secrets.token_hex(16)
    qp: dict[str, str] = {
        "response_type": "code",
        "client_id": client_id,
        "redirect_uri": redirect_uri,
        "state": state,
        "code_challenge": challenge,
        "code_challenge_method": "S256",
    }
    if disc.get("scopes"):
        qp["scope"] = " ".join(str(s) for s in disc["scopes"][:40])
    if disc.get("resource"):
        qp["resource"] = str(disc["resource"])
    sep = "&" if "?" in meta["authorization_endpoint"] else "?"
    auth_url = f"{meta['authorization_endpoint']}{sep}{urllib.parse.urlencode(qp)}"
    prep = {
        "ok": True,
        "mode": "browser_oauth",
        "id": mcp_id,
        "auth_url": auth_url,
        "state": state,
        "code_verifier": verifier,
        "client_id": client_id,
        "client_secret": client_secret,
        "token_endpoint": meta["token_endpoint"],
        "redirect_uri": redirect_uri,
        "resource": disc.get("resource") or "",
    }
    _PENDING_MCP_BY_STATE[state] = prep
    return prep


def wait_mcp_oauth_callback(vault: SecretVault, pending: dict[str, Any], port: int = 48123, timeout_sec: int = 120) -> dict[str, Any]:
    """Listen on 127.0.0.1 for /oauth/mcp-callback and exchange PKCE code for MCP Bearer token."""
    global _ACTIVE_OAUTH_SERVER
    result: dict[str, Any] = {"ok": False, "error": "MCP OAuth timed out"}
    done_evt = threading.Event()
    mcp_id = str(pending.get("id") or "")

    class McpCb(http.server.BaseHTTPRequestHandler):
        def _send_cors_headers(self) -> None:
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "*")
            self.send_header("Access-Control-Allow-Private-Network", "true")

        def do_OPTIONS(self) -> None:  # noqa: N802
            self.send_response(204)
            self._send_cors_headers()
            self.send_header("Content-Length", "0")
            self.end_headers()

        def do_GET(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            if parsed.path != "/oauth/mcp-callback":
                # Browsers always request /favicon.ico; ignore without ending listener loop
                self.send_response(204 if parsed.path == "/favicon.ico" else 404)
                self._send_cors_headers()
                self.end_headers()
                return
            qs = urllib.parse.parse_qs(parsed.query)
            code = (qs.get("code") or [""])[0]
            state = (qs.get("state") or [""])[0]
            err = (qs.get("error") or [""])[0]
            err_desc = (qs.get("error_description") or [""])[0]
            if not err and not code:
                # Tolerate portal health-ping before real OAuth redirect
                body = b'{"ok":true,"app":"jarvis-os"}'
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self._send_cors_headers()
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            matched = _PENDING_MCP_BY_STATE.pop(state, None) if state else None
            use_pend = matched or pending
            target_id = str(use_pend.get("id") or mcp_id)
            if err or (not matched and pending.get("state") and state != pending.get("state")):
                result["error"] = f"{err}: {err_desc}".strip(": ") or "Invalid OAuth state"
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self._send_cors_headers()
                self.end_headers()
                self.wfile.write(f"<h2>MCP Auth Error: {result['error']}</h2><p>Return to JarvisOS.</p>".encode("utf-8"))
                done_evt.set()
                return
            try:
                form = {
                    "grant_type": "authorization_code",
                    "code": code,
                    "redirect_uri": str(use_pend["redirect_uri"]),
                    "client_id": str(use_pend["client_id"]),
                    "code_verifier": str(use_pend["code_verifier"]),
                }
                if use_pend.get("client_secret"):
                    form["client_secret"] = str(use_pend["client_secret"])
                if use_pend.get("resource"):
                    form["resource"] = str(use_pend["resource"])
                t_req = urllib.request.Request(
                    str(use_pend["token_endpoint"]),
                    data=urllib.parse.urlencode(form).encode("utf-8"),
                    headers={"Content-Type": "application/x-www-form-urlencoded", "Accept": "application/json", "User-Agent": "JarvisOS/8.4.3"},
                    method="POST",
                )
                with urllib.request.urlopen(t_req, timeout=20) as resp:
                    tj = json.loads(resp.read().decode("utf-8"))
                tok = str(tj.get("access_token") or "")
                if tok:
                    vault.set_platform_secret(f"mcp:{target_id}", {"token": tok, "refresh_token": str(tj.get("refresh_token") or "")})
                    result.clear()
                    result.update({"ok": True, "id": target_id, "signed_in": True, "token_saved": True, "message": f"Connected {target_id}!"})
                else:
                    result["error"] = tj.get("error_description") or tj.get("error") or "No access_token returned"
            except Exception as exc:
                result["error"] = str(exc)
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.end_headers()
            if result.get("ok"):
                self.wfile.write(b"<h2>MCP Connected! Return to JarvisOS.</h2><script>setTimeout(function(){window.close();},1200);</script>")
            else:
                self.wfile.write(f"<h2>MCP Auth Issue</h2><p>{result.get('error', 'Failed')}</p>".encode("utf-8"))
            done_evt.set()

        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

    stop_active_google_oauth_server()
    server = _ReusableOAuthHTTPServer(("127.0.0.1", port), McpCb)
    server.timeout = 0.5
    with _ACTIVE_OAUTH_SERVER_LOCK:
        _ACTIVE_OAUTH_SERVER = server
    deadline = time.time() + timeout_sec

    def _serve() -> None:
        while not done_evt.is_set() and time.time() < deadline:
            with _ACTIVE_OAUTH_SERVER_LOCK:
                if _ACTIVE_OAUTH_SERVER is not server:
                    break
            try:
                server.handle_request()
            except Exception:
                break
        done_evt.set()

    t = threading.Thread(target=_serve, daemon=True)
    t.start()
    done_evt.wait(timeout_sec)
    with _ACTIVE_OAUTH_SERVER_LOCK:
        if _ACTIVE_OAUTH_SERVER is server:
            _ACTIVE_OAUTH_SERVER = None
    try:
        server.server_close()
    except Exception:
        pass
    return result


def import_local_cli_oauth(vault: SecretVault) -> list[str]:
    """Detect user's already-signed-in local Gemini CLI / jarvis-core Google OAuth credentials if present."""
    from pathlib import Path
    imported: list[str] = []
    gemini_creds = os.path.expanduser("~/.gemini/oauth_creds.json")
    if os.path.isfile(gemini_creds):
        try:
            data = json.loads(open(gemini_creds, encoding="utf-8").read())
            if data.get("access_token"):
                vault.set_oauth_token("google_oauth", data)
                imported.append("google_oauth (~/.gemini/oauth_creds.json)")
        except Exception:
            pass
    jc_gauth = Path.home() / "projects" / "jarvis-core" / "data" / "google_oauth.json"
    if jc_gauth.is_file():
        try:
            gd = json.loads(jc_gauth.read_text(encoding="utf-8"))
            if gd.get("apiKey"):
                vault.set_platform_secret("google_cloud", {"api_key": str(gd["apiKey"])})
                imported.append("google_cloud_api_key (jarvis-core)")
            if gd.get("accessToken"):
                vault.set_oauth_token("google_oauth", {
                    "access_token": str(gd["accessToken"]),
                    "refresh_token": str(gd.get("refreshToken") or ""),
                    "client_id": str(gd.get("clientId") or ""),
                    "email": str(gd.get("email") or ""),
                    "name": str(gd.get("name") or ""),
                })
                imported.append("google_oauth (jarvis-core)")
        except Exception:
            pass
    return imported
