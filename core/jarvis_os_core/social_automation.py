"""Instagram (GitHub Instagram-CLI-python / instagrapi), YouTube, and 100-Day Social Scheduler."""

from __future__ import annotations

import datetime
import json
import os
import re
import shutil
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any

INSTA_REPO_URL = "https://github.com/geetxnshgoyal/Instagram-CLI-python"
AUTOSOCIAL_REPO_URL = "https://github.com/Katzca/AutoSocial"


def _social_dir() -> Path:
    d = Path(os.environ.get("JARVIS_OS_HOME", Path.home() / ".jarvis-os")) / "social"
    d.mkdir(parents=True, exist_ok=True)
    return d


def _tools_dir() -> Path:
    d = Path.home() / ".jarvis-tools"
    d.mkdir(parents=True, exist_ok=True)
    return d


def install_insta_repo() -> dict[str, Any]:
    """Clone `geetxnshgoyal/Instagram-CLI-python` and ensure `instagrapi` is ready."""
    tdir = _tools_dir()
    repo_dir = tdir / "Instagram-CLI-python"
    logs: list[str] = []
    if shutil.which("git"):
        try:
            if (repo_dir / ".git").is_dir():
                r = subprocess.run(["git", "-C", str(repo_dir), "pull", "--ff-only"], capture_output=True, text=True, timeout=120)
            else:
                r = subprocess.run(["git", "clone", "--depth", "1", INSTA_REPO_URL, str(repo_dir)], capture_output=True, text=True, timeout=180)
            logs.append((r.stdout or "") + (r.stderr or ""))
        except Exception as exc:
            logs.append(f"git clone note: {exc}")
    else:
        logs.append("git binary missing; using pip/ZIP fallback")

    pip_ok = False
    try:
        pr = subprocess.run(
            [sys.executable, "-m", "pip", "install", "--quiet", "instagrapi", "pillow", "requests"],
            capture_output=True,
            text=True,
            timeout=180,
        )
        pip_ok = pr.returncode == 0
        if pr.stdout or pr.stderr:
            logs.append((pr.stdout or "") + (pr.stderr or ""))
    except Exception as exc:
        logs.append(f"pip note: {exc}")

    return {
        "ok": repo_dir.is_dir() or pip_ok,
        "repo_url": INSTA_REPO_URL,
        "repo_dir": str(repo_dir),
        "instagrapi_ready": _has_instagrapi(),
        "output": "\n".join(x.strip() for x in logs if x.strip())[:1500],
    }


def _has_instagrapi() -> bool:
    try:
        import instagrapi  # type: ignore  # noqa: F401
        return True
    except Exception:
        return False


def _load_ig_client(
    username: str = "",
    password: str = "",
    sessionid: str = "",
    repo_dir: str = "",
    verification_code: str = "",
):
    if repo_dir:
        rp = os.path.expanduser(repo_dir)
        if os.path.isdir(rp) and rp not in sys.path:
            sys.path.insert(0, rp)
    from instagrapi import Client  # type: ignore

    u = username.strip().lstrip("@")
    p = password.strip()
    s = sessionid.strip()
    vcode = verification_code.strip()

    sfile = _social_dir() / "ig_session.json"
    cl = Client()
    if sfile.is_file():
        try:
            cl.load_settings(str(sfile))
        except Exception:
            pass
    if u and p:
        if vcode:
            cl.login(u, p, verification_code=vcode)
        else:
            cl.login(u, p)
    elif s:
        cl.login_by_sessionid(s)
    elif sfile.is_file():
        cl.get_timeline_feed()
    else:
        raise RuntimeError("Instagram username + password required")
    cl.dump_settings(str(sfile))
    return cl


def login_instagram(
    username: str = "",
    password: str = "",
    sessionid: str = "",
    repo_dir: str = "",
    verification_code: str = "",
) -> dict[str, Any]:
    if not _has_instagrapi():
        inst = install_insta_repo()
        if not inst.get("instagrapi_ready"):
            return {
                "ok": False,
                "error": "instagrapi Python module install failed. Check network or click 'Install Insta GitHub Repo'.",
            }
    try:
        u_clean = username.strip().lstrip("@")
        cl = _load_ig_client(
            username=u_clean,
            password=password,
            sessionid=sessionid,
            repo_dir=repo_dir,
            verification_code=verification_code,
        )
        uid = str(getattr(cl, "user_id", "") or "")
        return {
            "ok": bool(uid),
            "user_id": uid,
            "username": u_clean or getattr(cl, "username", ""),
            "session_file": str(_social_dir() / "ig_session.json"),
            "message": f"Instagram signed in cleanly as @{u_clean or getattr(cl, 'username', uid)}!",
        }
    except Exception as exc:
        msg = str(exc)
        low = msg.lower()
        needs_code = any(k in low for k in ("two-factor", "2fa", "challenge", "verification_code", "checkpoint", "sms", "email"))
        return {
            "ok": False,
            "needs_code": needs_code,
            "error": f"Instagram login failed: {msg}",
            "message": "Enter the 6-digit 2FA / Email OTP code from Instagram and tap Login again." if needs_code else f"Instagram login failed: {msg}",
        }


def upload_instagram_reel(
    video_path: str,
    caption: str,
    username: str = "",
    password: str = "",
    sessionid: str = "",
    repo_dir: str = "",
) -> dict[str, Any]:
    vp = Path(os.path.expanduser(video_path))
    if not vp.is_file():
        return {"ok": False, "error": f"Video file not found: {vp}"}
    if not _has_instagrapi():
        return {"ok": False, "error": "instagrapi missing — run 'Install Insta GitHub Repo' first."}
    try:
        cl = _load_ig_client(username=username, password=password, sessionid=sessionid, repo_dir=repo_dir)
        media = cl.clip_upload(vp, caption=caption or "Posted via JarvisOS")
        code = getattr(media, "code", "") or ""
        mid = str(getattr(media, "pk", "") or getattr(media, "id", "") or "")
        url = f"https://www.instagram.com/reel/{code}/" if code else "https://www.instagram.com/"
        return {"ok": True, "media_id": mid, "code": code, "url": url, "message": f"Instagram Reel uploaded: {url}"}
    except Exception as exc:
        return {"ok": False, "error": f"Instagram upload error: {exc}"}


def upload_youtube_video(
    video_path: str,
    title: str,
    description: str,
    oauth_token: str = "",
    privacy: str = "public",
) -> dict[str, Any]:
    vp = Path(os.path.expanduser(video_path))
    if not vp.is_file():
        return {"ok": False, "error": f"Video file not found: {vp}"}
    tok = (oauth_token or "").strip()
    if not tok:
        return {"ok": False, "error": "YouTube Google OAuth token missing — Sign In via Google first."}
    try:
        meta = json.dumps({
            "snippet": {
                "title": (title or "JarvisOS Short")[:95],
                "description": (description or title or "Automated by JarvisOS")[:4500],
                "tags": ["JarvisOS", "Shorts", "AI"],
                "categoryId": "22",
            },
            "status": {
                "privacyStatus": privacy or "public",
                "selfDeclaredMadeForKids": False,
            },
        }).encode("utf-8")
        raw_bytes = vp.read_bytes()
        init_req = urllib.request.Request(
            "https://www.googleapis.com/upload/youtube/v3/videos?uploadType=resumable&part=snippet,status",
            data=meta,
            headers={
                "Authorization": f"Bearer {tok}",
                "Content-Type": "application/json; charset=utf-8",
                "X-Upload-Content-Length": str(len(raw_bytes)),
                "X-Upload-Content-Type": "video/mp4",
            },
            method="POST",
        )
        with urllib.request.urlopen(init_req, timeout=30) as resp:
            upload_url = resp.headers.get("Location") or ""
        if not upload_url:
            return {"ok": False, "error": "YouTube resumable upload did not return Location URL"}
        put_req = urllib.request.Request(
            upload_url,
            data=raw_bytes,
            headers={"Authorization": f"Bearer {tok}", "Content-Type": "video/mp4"},
            method="PUT",
        )
        with urllib.request.urlopen(put_req, timeout=180) as up_resp:
            body = json.loads(up_resp.read().decode("utf-8") or "{}")
        vid_id = str(body.get("id") or "")
        return {
            "ok": bool(vid_id),
            "video_id": vid_id,
            "url": f"https://youtu.be/{vid_id}" if vid_id else "",
            "message": f"YouTube uploaded: https://youtu.be/{vid_id}" if vid_id else "YouTube upload finished",
        }
    except urllib.error.HTTPError as exc:
        err_txt = exc.read().decode("utf-8", errors="replace")[:300]
        return {"ok": False, "error": f"YouTube HTTP {exc.code}: {err_txt}"}
    except Exception as exc:
        return {"ok": False, "error": f"YouTube upload error: {exc}"}


def build_batch_schedule_items(
    topic: str,
    reference_url: str = "",
    count: int = 30,
    daily_time: str = "19:00",
    platforms: str = "instagram,youtube",
    aspect: int = 0,
    duration_sec: int = 16,
    titles: list[str] | None = None,
) -> list[dict[str, Any]]:
    """Create `1..100` sequential 1-per-day social campaign entries starting today."""
    n = max(1, min(100, int(count or 1)))
    dtime = (daily_time or "19:00").strip()
    if not re.match(r"^\d{1,2}:\d{2}$", dtime):
        dtime = "19:00"
    plats = (platforms or "instagram,youtube").strip() or "instagram,youtube"
    base = (topic or "Daily Viral AI Reel").strip() or "Daily Viral AI Reel"
    batch_id = f"b_{uuid.uuid4().hex[:8]}"
    angles = [
        "Hook Secret", "Pro Workflow", "Before vs After", "Speed Hack",
        "Common Mistake", "Step-by-Step", "Real Result", "Tool Breakdown",
    ]
    today = datetime.date.today()
    items: list[dict[str, Any]] = []
    for idx in range(n):
        dt = (today + datetime.timedelta(days=idx)).isoformat()
        title = (
            str(titles[idx]).strip()
            if titles and idx < len(titles) and str(titles[idx]).strip()
            else f"{base} — Part #{idx + 1} ({angles[idx % len(angles)]})"
        )[:88]
        caption = f"{title}\n\nDay #{idx + 1}/{n} automated by JarvisOS\n#JarvisOS #AI #Reels #Shorts"
        items.append({
            "id": f"sp_{batch_id}_{idx + 1:03d}",
            "batch_id": batch_id,
            "scheduled_date": dt,
            "schedule_time": dtime,
            "platforms": plats,
            "title": title,
            "caption": caption,
            "topic": title,
            "source_ref": (reference_url or "").strip(),
            "aspect": int(aspect),
            "duration_sec": int(duration_sec),
            "video_path": "",
            "video_uri": "",
            "thumb_uri": "",
            "status": "PENDING",
        })
    return items
