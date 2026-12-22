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


def build_google_pkce_auth_url(
    client_id: str,
    redirect_uri: str = "http://127.0.0.1:48123/oauth2callback",
    scopes: list[str] | None = None,
) -> dict[str, str]:
    """Generate a standard PKCE Google OAuth2 authorization URL."""
    if not client_id.strip():
        raise ValueError("Google OAuth Client ID is required (configured in Auth settings).")
    verifier = base64.urlsafe_b64encode(secrets.token_bytes(32)).decode("ascii").rstrip("=")
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).decode("ascii").rstrip("=")
    state = secrets.token_urlsafe(16)
    scope_str = " ".join(
        scopes
        or [
            "openid",
            "email",
            "profile",
            "https://www.googleapis.com/auth/generative-language.retriever",
            "https://www.googleapis.com/auth/cloud-platform",
        ]
    )
    params = urllib.parse.urlencode({
        "client_id": client_id.strip(),
        "redirect_uri": redirect_uri,
        "response_type": "code",
        "scope": scope_str,
        "access_type": "offline",
        "prompt": "consent",
        "state": state,
        "code_challenge": challenge,
        "code_challenge_method": "S256",
    })
    return {
        "auth_url": f"https://accounts.google.com/o/oauth2/v2/auth?{params}",
        "code_verifier": verifier,
        "state": state,
        "redirect_uri": redirect_uri,
    }


def wait_google_pkce_callback(
    vault: SecretVault,
    client_id: str,
    code_verifier: str,
    expected_state: str,
    port: int = 48123,
    client_secret: str = "",
    timeout_sec: int = 120,
) -> dict[str, Any]:
    """Wait on 127.0.0.1 loopback HTTP server for Google OAuth code and exchange for tokens."""
    result: dict[str, Any] = {"ok": False, "error": "Timed out waiting for sign-in"}
    done_evt = threading.Event()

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
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.end_headers()
            if err or not code or state != expected_state:
                result["error"] = err or "Invalid state or missing authorization code"
                self.wfile.write(b"<h2>Sign-In Failed. You can close this tab.</h2>")
                done_evt.set()
                return
            self.wfile.write(b"<h2>JarvisOS Google Sign-In Complete! Return to JarvisOS.</h2>")
            try:
                form = {
                    "client_id": client_id.strip(),
                    "code": code,
                    "code_verifier": code_verifier,
                    "redirect_uri": f"http://127.0.0.1:{port}/oauth2callback",
                    "grant_type": "authorization_code",
                }
                if client_secret:
                    form["client_secret"] = client_secret
                req = urllib.request.Request(
                    "https://oauth2.googleapis.com/token",
                    data=urllib.parse.urlencode(form).encode("utf-8"),
                    headers={"Content-Type": "application/x-www-form-urlencoded"},
                    method="POST",
                )
                with urllib.request.urlopen(req, timeout=20) as resp:
                    tok = json.loads(resp.read().decode("utf-8"))
                vault.set_oauth_token("google_oauth", {**tok, "obtained_at": time.time()})
                result.clear()
                result.update({"ok": True, "provider": "google_oauth"})
            except Exception as exc:
                result["error"] = str(exc)
            done_evt.set()

        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

    server = http.server.HTTPServer(("127.0.0.1", port), CallbackHandler)
    t = threading.Thread(target=lambda: server.handle_request(), daemon=True)
    t.start()
    done_evt.wait(timeout_sec)
    try:
        server.server_close()
    except Exception:
        pass
    return result


def import_local_cli_oauth(vault: SecretVault) -> list[str]:
    """Detect user's already-signed-in local Gemini CLI / gh CLI credentials if present."""
    imported: list[str] = []
    # Standard Gemini CLI oauth creds location (~/.gemini/oauth_creds.json)
    gemini_creds = os.path.expanduser("~/.gemini/oauth_creds.json")
    if os.path.isfile(gemini_creds):
        try:
            data = json.loads(open(gemini_creds, encoding="utf-8").read())
            if data.get("access_token"):
                vault.set_oauth_token("google_oauth", data)
                imported.append("google_oauth (~/.gemini/oauth_creds.json)")
        except Exception:
            pass
    return imported
