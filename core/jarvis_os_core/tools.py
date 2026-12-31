"""Pre-installed Tool Suite for JarvisOS (Zero-Setup Built-in Agent Tools + MCP Client).

Every tool is pre-registered out of the box without needing external setup:
- File & Code: read_file, write_file, edit_file, list_files, grep_search
- Shell & Async Tasks: run_command, manage_task
- Web Search & Autonomous Browser: search_web, fetch_url, browser_action (CDP/Playwright/DOM fallback)
- Platforms: git_status_diff, github_api, vercel_api
- JarvisOS Native State: notes_manage, memory_manage, checkpoint_manage, schedule_create, mcp_call
"""

from __future__ import annotations

import html
import http.cookiejar
import json
import os
import re
import shlex
import shutil
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any

from .coding_tools import (
    exec_code_symbols,
    exec_find_files,
    exec_git_tool,
    exec_multi_edit,
    exec_project_check,
)
from .config import (
    DATA_DIR,
    auto_match_skills_plugins,
    extract_capability_keywords,
    get_skills_catalog_summary,
    load_skill_plugin_detail,
    search_skills_catalog,
)
from .db import JarvisDatabase
from .vault import SecretVault


class BackgroundTaskManager:
    """Tracks persistent working directory & foreground/background shell tasks cleanly across turns."""

    def __init__(self) -> None:
        self._tasks: dict[str, dict[str, Any]] = {}
        self._lock = threading.Lock()
        self._cwd: str = str(Path.home() / "projects" if (Path.home() / "projects").is_dir() else Path.home())

    def get_cwd(self) -> str:
        return self._cwd

    def _build_env(self) -> dict[str, str]:
        env = dict(os.environ)
        env.setdefault("TERM", "xterm-256color")
        env.setdefault("LANG", "C.UTF-8")
        if "TMPDIR" not in env:
            alt_tmp = str(Path.home() / ".jarvis-os" / "tmp")
            os.makedirs(alt_tmp, exist_ok=True)
            env["TMPDIR"] = alt_tmp
        return env

    def run(self, command: str, cwd: str = "", timeout_sec: int = 45, background: bool = False) -> dict[str, Any]:
        task_id = f"task-{uuid.uuid4().hex[:8]}"
        req_cwd = os.path.expanduser(cwd.strip()) if cwd else ""
        work_dir = req_cwd if (req_cwd and os.path.isdir(req_cwd)) else (self._cwd if os.path.isdir(self._cwd) else str(Path.home()))
        env = self._build_env()
        marker = "__JARVIS_CWD__="
        if not background:
            wrapped = f"{command}\n__j_rc=$?\nprintf '\\n{marker}%s\\n' \"$PWD\"\nexit $__j_rc"
            try:
                proc = subprocess.run(
                    wrapped,
                    shell=True,
                    cwd=work_dir,
                    env=env,
                    capture_output=True,
                    text=True,
                    timeout=min(180, max(2, int(timeout_sec or 45))),
                )
                stdout = proc.stdout or ""
                if marker in stdout:
                    lines = stdout.splitlines()
                    kept = []
                    for ln in lines:
                        if ln.startswith(marker):
                            new_dir = ln[len(marker):].strip()
                            if os.path.isdir(new_dir):
                                self._cwd = new_dir
                        else:
                            kept.append(ln)
                    stdout = "\n".join(kept)
                return {
                    "ok": proc.returncode == 0,
                    "exit_code": proc.returncode,
                    "cwd": self._cwd,
                    "stdout": stdout[-12000:],
                    "stderr": (proc.stderr or "")[-4000:],
                }
            except subprocess.TimeoutExpired as e:
                return {
                    "ok": False,
                    "exit_code": -1,
                    "cwd": self._cwd,
                    "stdout": (e.stdout or b"").decode("utf-8", errors="replace")[-6000:] if isinstance(e.stdout, bytes) else (e.stdout or ""),
                    "stderr": f"Command timed out after {timeout_sec}s",
                }

        proc = subprocess.Popen(
            command,
            shell=True,
            cwd=work_dir,
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            stdin=subprocess.PIPE,
            text=True,
        )
        rec: dict[str, Any] = {"id": task_id, "command": command, "cwd": work_dir, "proc": proc, "logs": [], "started_at": time.time(), "done": False, "exit_code": None}

        def reader() -> None:
            try:
                assert proc.stdout is not None
                for line in proc.stdout:
                    with self._lock:
                        rec["logs"].append(line)
                        if len(rec["logs"]) > 500:
                            rec["logs"] = rec["logs"][-400:]
            finally:
                try:
                    if proc.stdout:
                        proc.stdout.close()
                except Exception:
                    pass
                try:
                    if proc.stdin:
                        proc.stdin.close()
                except Exception:
                    pass
                code = proc.wait()
                with self._lock:
                    rec["done"] = True
                    rec["exit_code"] = code

        t_reader = threading.Thread(target=reader, daemon=True)
        rec["thread"] = t_reader
        t_reader.start()
        with self._lock:
            self._tasks[task_id] = rec
        return {"ok": True, "background": True, "task_id": task_id, "cwd": work_dir}

    def manage(self, action: str, task_id: str = "", text_input: str = "") -> dict[str, Any]:
        with self._lock:
            if action == "list":
                return {
                    "tasks": [
                        {
                            "id": tid,
                            "command": t["command"],
                            "done": t["done"],
                            "exit_code": t["exit_code"],
                            "lines": len(t["logs"]),
                        }
                        for tid, t in self._tasks.items()
                    ]
                }
            t = self._tasks.get(task_id)
            if not t:
                return {"ok": False, "error": f"Unknown task_id: {task_id}"}
            if action == "status":
                return {"id": task_id, "done": t["done"], "exit_code": t["exit_code"], "output": "".join(t["logs"][-120:])}
            if action == "kill":
                t["proc"].terminate()
                try:
                    t["proc"].wait(timeout=2)
                except Exception:
                    t["proc"].kill()
                for pipe in (t["proc"].stdout, t["proc"].stdin):
                    try:
                        if pipe and not pipe.closed:
                            pipe.close()
                    except Exception:
                        pass
                return {"ok": True, "killed": task_id}
            if action == "send_input":
                if t["proc"].stdin and not t["proc"].stdin.closed:
                    t["proc"].stdin.write(text_input + "\n")
                    t["proc"].stdin.flush()
                return {"ok": True}
            return {"ok": False, "error": f"Unsupported action: {action}"}


class AutonomousBrowserController:
    """Self-controlled built-in Browser Engine (Persistent Cookie Vault + DOM + Headless Run).

    Works autonomously even headless without needing a user to click step-by-step:
    persists MozillaCookieJar cookies + session sites to disk across restarts and upgrades to
    Playwright persistent user_data_dir context on Linux desktop when installed.
    """

    def __init__(self, state_dir: Path | None = None) -> None:
        self.state_dir: Path = Path(state_dir) if state_dir else (Path(os.environ.get("JARVIS_OS_HOME", str(DATA_DIR))))
        self.cookie_path: Path = self.state_dir / "browser_cookies.txt"
        self.profile_dir: Path = self.state_dir / "browser_profile"
        self.url: str = "about:blank"
        self.title: str = "JarvisOS Browser"
        self.html: str = ""
        self.text: str = ""
        self.elements: list[dict[str, str]] = []
        self.form_values: dict[str, str] = {}
        self.cookie_jar = http.cookiejar.MozillaCookieJar(str(self.cookie_path))
        self._load_cookies()
        self._opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookie_jar))

    def _load_cookies(self) -> None:
        try:
            if self.cookie_path.is_file() and self.cookie_path.stat().st_size > 0:
                self.cookie_jar.load(ignore_discard=True, ignore_expires=True)
        except Exception:
            pass

    def _save_cookies(self) -> None:
        try:
            self.cookie_path.parent.mkdir(parents=True, exist_ok=True)
            self.cookie_jar.save(ignore_discard=True, ignore_expires=True)
        except Exception:
            pass

    def list_saved_sites(self) -> list[dict[str, Any]]:
        self._load_cookies()
        counts: dict[str, int] = {}
        for c in self.cookie_jar:
            dom = str(getattr(c, "domain", "") or "").lstrip(".")
            if dom:
                counts[dom] = counts.get(dom, 0) + 1
        return [{"domain": d, "cookies_count": cnt, "headless_ready": True} for d, cnt in sorted(counts.items())]

    def save_session_cookies(self, url: str, cookie_header: str = "") -> dict[str, Any]:
        parsed = urllib.parse.urlparse(url if "://" in str(url or "") else f"https://{url}")
        host = (parsed.hostname or "").lower()
        if not host:
            return {"ok": False, "error": "Invalid URL"}
        saved = 0
        now_exp = int(time.time()) + 86400 * 30
        if cookie_header.strip():
            for part in cookie_header.split(";"):
                if "=" not in part:
                    continue
                k, _, v = part.strip().partition("=")
                k = k.strip()
                if not k:
                    continue
                ck = http.cookiejar.Cookie(
                    version=0, name=k, value=v.strip(), port=None, port_specified=False,
                    domain=host, domain_specified=True, domain_initial_dot=False,
                    path="/", path_specified=True, secure=(parsed.scheme == "https"),
                    expires=now_exp, discard=False, comment=None, comment_url=None, rest={},
                )
                self.cookie_jar.set_cookie(ck)
                saved += 1
        self._save_cookies()
        sites = self.list_saved_sites()
        host_cnt = next((s["cookies_count"] for s in sites if host.endswith(s["domain"]) or s["domain"] == host), saved)
        return {"ok": True, "domain": host, "cookies_count": host_cnt, "saved_sites": sites}

    def clear_site_cookies(self, host_or_url: str = "") -> dict[str, Any]:
        raw = str(host_or_url or "").strip().lower()
        if not raw:
            self.cookie_jar.clear()
        else:
            host = (urllib.parse.urlparse(raw if "://" in raw else f"https://{raw}").hostname or raw).lstrip(".")
            to_del = [c for c in self.cookie_jar if host in str(getattr(c, "domain", "")).lower()]
            for c in to_del:
                try:
                    self.cookie_jar.clear(domain=c.domain, path=c.path, name=c.name)
                except Exception:
                    pass
        self._save_cookies()
        return {"ok": True, "saved_sites": self.list_saved_sites()}

    def _profiles_dir(self) -> Path:
        p = self.state_dir / "browser_profiles"
        p.mkdir(parents=True, exist_ok=True)
        return p

    def list_profiles(self, site_filter: str = "") -> dict[str, Any]:
        pdir = self._profiles_dir()
        meta_p = pdir / "profiles.json"
        meta: dict[str, Any] = {}
        if meta_p.is_file():
            try:
                meta = json.loads(meta_p.read_text(encoding="utf-8", errors="ignore"))
            except Exception:
                meta = {}
        items = list(meta.get("profiles") or [])
        if site_filter:
            sf = site_filter.lower()
            items = [it for it in items if sf in str(it.get("site") or it.get("url") or "flow").lower() or sf in str(it.get("name") or "").lower()]
        return {"ok": True, "active": meta.get("active", ""), "profiles": items}

    def save_profile(self, name: str = "", url: str = "") -> dict[str, Any]:
        pdir = self._profiles_dir()
        meta_p = pdir / "profiles.json"
        meta: dict[str, Any] = {"active": "", "profiles": []}
        if meta_p.is_file():
            try:
                meta = json.loads(meta_p.read_text(encoding="utf-8", errors="ignore"))
            except Exception:
                pass
        profiles = list(meta.get("profiles") or [])
        q_in = str(name or "").strip()
        existing = next((p for p in profiles if q_in and (q_in.lower() == str(p.get("id", "")).lower() or q_in.lower() == str(p.get("name", "")).lower())), None)
        label = str(existing.get("name") if existing else (q_in or f"Flow Account #{len(profiles) + 1}"))
        pid = str(existing.get("id") if existing else (re.sub(r"[^a-z0-9]+", "_", label.lower()).strip("_") or f"profile_{len(profiles) + 1}"))
        cfile = pdir / f"{pid}.txt"
        self._load_cookies()
        try:
            jar_copy = http.cookiejar.MozillaCookieJar(str(cfile))
            for c in self.cookie_jar:
                jar_copy.set_cookie(c)
            jar_copy.save(ignore_discard=True, ignore_expires=True)
        except Exception:
            if self.cookie_path.is_file():
                cfile.write_text(self.cookie_path.read_text(encoding="utf-8", errors="ignore"), encoding="utf-8")
        entry = {"id": pid, "name": label, "site": str(url or self.url or "https://labs.google/fx/tools/flow"), "updated_at": int(time.time())}
        profiles = [p for p in profiles if p.get("id") != pid]
        profiles.insert(0, entry)
        meta = {"active": pid, "profiles": profiles}
        meta_p.write_text(json.dumps(meta, indent=2), encoding="utf-8")
        return {"ok": True, "active": pid, "profile": entry, "profiles": profiles}

    def switch_profile(self, name_or_id: str = "") -> dict[str, Any]:
        pdir = self._profiles_dir()
        meta_p = pdir / "profiles.json"
        if not meta_p.is_file():
            return {"ok": False, "error": "No saved browser profiles"}
        meta = json.loads(meta_p.read_text(encoding="utf-8", errors="ignore"))
        q = str(name_or_id or "").strip().lower()
        target = next((p for p in (meta.get("profiles") or []) if str(p.get("id", "")).lower() == q or str(p.get("name", "")).lower() == q), None)
        if not target:
            return {"ok": False, "error": f"Profile not found: {name_or_id}"}
        pid = str(target["id"])
        cfile = pdir / f"{pid}.txt"
        self.cookie_jar.clear()
        if cfile.is_file() and cfile.stat().st_size > 0:
            try:
                tmp_jar = http.cookiejar.MozillaCookieJar(str(cfile))
                tmp_jar.load(ignore_discard=True, ignore_expires=True)
                for c in tmp_jar:
                    self.cookie_jar.set_cookie(c)
            except Exception:
                pass
        self._save_cookies()
        meta["active"] = pid
        meta_p.write_text(json.dumps(meta, indent=2), encoding="utf-8")
        return {"ok": True, "active": pid, "profile": target, "saved_sites": self.list_saved_sites()}

    def new_profile(self, name: str = "", url: str = "") -> dict[str, Any]:
        cur = self.list_profiles()
        active_id = str(cur.get("active") or "")
        if not active_id and self.list_saved_sites():
            self.save_profile("Flow Account #1", url or "https://labs.google/fx/tools/flow")
        elif active_id:
            self.save_profile(active_id, url or "https://labs.google/fx/tools/flow")
        pdir = self._profiles_dir()
        meta_p = pdir / "profiles.json"
        if meta_p.is_file():
            try:
                m = json.loads(meta_p.read_text(encoding="utf-8", errors="ignore"))
                m["active"] = ""
                meta_p.write_text(json.dumps(m, indent=2), encoding="utf-8")
            except Exception:
                pass
        self.clear_site_cookies("google")
        self.clear_site_cookies("labs.google")
        target_url = str(url or "https://labs.google/fx/tools/flow")
        return {"ok": True, "cleared_active_session": True, "login_url": target_url, "profiles": self.list_profiles().get("profiles", [])}

    def delete_profile(self, name_or_id: str = "") -> dict[str, Any]:
        pdir = self._profiles_dir()
        meta_p = pdir / "profiles.json"
        if not meta_p.is_file():
            return {"ok": True, "profiles": []}
        meta = json.loads(meta_p.read_text(encoding="utf-8", errors="ignore"))
        q = str(name_or_id or "").strip().lower()
        kept = [p for p in (meta.get("profiles") or []) if str(p.get("id", "")).lower() != q and str(p.get("name", "")).lower() != q]
        for f in pdir.glob("*.txt"):
            if f.stem.lower() == q:
                f.unlink(missing_ok=True)
        if str(meta.get("active") or "").lower() == q:
            meta["active"] = ""
        meta["profiles"] = kept
        meta_p.write_text(json.dumps(meta, indent=2), encoding="utf-8")
        return {"ok": True, "profiles": kept}

    def _parse_dom(self, raw_html: str, base_url: str) -> None:
        self.html = raw_html
        t_match = re.search(r"<title[^>]*>(.*?)</title>", raw_html, flags=re.I | re.S)
        self.title = html.unescape(t_match.group(1).strip()) if t_match else base_url
        clean = re.sub(r"<(script|style|noscript)[^>]*>.*?</\1>", " ", raw_html, flags=re.I | re.S)
        self.text = html.unescape(re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", clean))).strip()[:12000]

        elems: list[dict[str, str]] = []
        idx = 1
        for tag, attrs, inner in re.findall(r"<(a|button|input|textarea|select)([^>]*)>(.*?)</\1>", raw_html, flags=re.I | re.S):
            href_m = re.search(r'href=["\']([^"\']+)["\']', attrs, re.I)
            id_m = re.search(r'(?:id|name)=["\']([^"\']+)["\']', attrs, re.I)
            label = html.unescape(re.sub(r"<[^>]+>", " ", inner)).strip()[:80]
            elems.append({
                "ref": f"e{idx}",
                "tag": tag.lower(),
                "label": label or (id_m.group(1) if id_m else ""),
                "href": urllib.parse.urljoin(base_url, href_m.group(1)) if href_m else "",
                "key": id_m.group(1) if id_m else "",
            })
            idx += 1
            if idx > 80:
                break
        for attrs in re.findall(r"<(input|textarea)\b([^>/]*)/?>", raw_html, flags=re.I):
            at_str = attrs[1]
            name_m = re.search(r'name=["\']([^"\']+)["\']', at_str, re.I)
            ph_m = re.search(r'placeholder=["\']([^"\']+)["\']', at_str, re.I)
            type_m = re.search(r'type=["\']([^"\']+)["\']', at_str, re.I)
            elems.append({
                "ref": f"e{idx}",
                "tag": attrs[0].lower(),
                "type": type_m.group(1) if type_m else "text",
                "key": name_m.group(1) if name_m else "",
                "label": ph_m.group(1) if ph_m else (name_m.group(1) if name_m else "input"),
                "href": "",
            })
            idx += 1
            if idx > 100:
                break
        self.elements = elems

    def action(self, op: str, url: str = "", ref: str = "", text: str = "", script: str = "") -> dict[str, Any]:
        if op in ("cookies_dump", "cookies_status"):
            return {"ok": True, "cookie_file": str(self.cookie_path), "saved_sites": self.list_saved_sites(), "headless_mode": True}
        if op == "wait_for":
            q_wait = str(ref or text or "").lower()
            found = q_wait in (self.text or "").lower() or any(q_wait in str(e.get("label", "")).lower() for e in self.elements)
            snap = self.snapshot()
            snap["matched"] = ref if found else ""
            snap["ok"] = bool(found or not q_wait)
            return snap
        if op == "clear_cookies":
            return self.clear_site_cookies(url or text or ref)
        if op == "list_profiles":
            return self.list_profiles(text or url or ref)
        if op == "save_profile":
            return self.save_profile(text or ref, url)
        if op == "switch_profile":
            return self.switch_profile(text or ref or url)
        if op == "new_profile":
            return self.new_profile(text or ref, url)
        if op == "delete_profile":
            return self.delete_profile(text or ref or url)
        if op == "screenshot":
            snap = self.snapshot()
            snap["screenshot_note"] = "Desktop HTTP DOM fallback (visual screenshot available inside Android GeckoView / Playwright)"
            return snap
        if op == "colab_run":
            code_txt = str(script or text or "").strip()
            target_url = str(url or self.url or "https://colab.research.google.com/#create=true").strip()
            try:
                import importlib.util
                if importlib.util.find_spec("playwright"):
                    from playwright.sync_api import sync_playwright  # type: ignore
                    self.profile_dir.mkdir(parents=True, exist_ok=True)
                    with sync_playwright() as pw:
                        ctx = pw.chromium.launch_persistent_context(str(self.profile_dir), headless=True)
                        pg = ctx.pages[0] if ctx.pages else ctx.new_page()
                        pg.goto(target_url, timeout=30000)
                        pg.wait_for_timeout(1500)
                        u_now = pg.url.lower()
                        if "accounts.google.com" in u_now or "signin" in u_now:
                            ctx.close()
                            return {"ok": False, "gate_detected": "login_required", "url": pg.url}
                        if code_txt:
                            ok_mon = pg.evaluate(
                                """(c) => {
                                    const ed = window.monaco && window.monaco.editor && window.monaco.editor.getEditors && window.monaco.editor.getEditors();
                                    if (ed && ed.length) { const tgt = ed[ed.length - 1]; tgt.focus(); const m = tgt.getModel && tgt.getModel(); if (m) { m.setValue(c); return true; } }
                                    return false;
                                }""",
                                code_txt,
                            )
                            if ok_mon:
                                pg.keyboard.press("Control+Enter")
                                pg.wait_for_timeout(1800)
                        out_txt = pg.evaluate("() => Array.from(document.querySelectorAll('.output_area,.output_text')).map(x=>x.innerText).join('\\n').slice(-2000)")
                        ctx.close()
                        return {"ok": True, "colab_ran": True, "injected_chars": len(code_txt), "output_preview": out_txt, "url": target_url}
            except Exception as exc:
                return {"ok": False, "error": f"Playwright colab_run failed: {exc}", "url": target_url}
            return {"ok": False, "needs_browser_or_tunnel": True, "url": target_url, "error": "Install playwright or use Android GeckoView browser_action(op='colab_run') / Colab 1-Cell MCP."}
        if op in ("press_key", "hover", "select_option"):
            return {"ok": True, "op": op, "ref": ref, "text": text, "url": self.url}
        if op == "login_visible":
            target_url = str(url or self.url or "").strip()
            if not target_url.startswith("http"):
                return {"ok": False, "error": "Valid http(s) URL required for login_visible"}
            try:
                import importlib.util
                if importlib.util.find_spec("playwright"):
                    from playwright.sync_api import sync_playwright  # type: ignore
                    self.profile_dir.mkdir(parents=True, exist_ok=True)
                    with sync_playwright() as pw:
                        ctx = pw.chromium.launch_persistent_context(str(self.profile_dir), headless=False)
                        pg = ctx.pages[0] if ctx.pages else ctx.new_page()
                        pg.goto(target_url, timeout=30000)
                        try:
                            pg.wait_for_timeout(int(float(text or "20") * 1000))
                        except Exception:
                            pass
                        cks = ctx.cookies()
                        now_exp = int(time.time()) + 86400 * 30
                        for ck in cks:
                            try:
                                self.cookie_jar.set_cookie(http.cookiejar.Cookie(
                                    version=0, name=ck["name"], value=ck["value"], port=None, port_specified=False,
                                    domain=ck["domain"], domain_specified=True, domain_initial_dot=ck["domain"].startswith("."),
                                    path=ck.get("path") or "/", path_specified=True, secure=bool(ck.get("secure")),
                                    expires=int(ck.get("expires") or now_exp) if (ck.get("expires") or -1) > 0 else now_exp,
                                    discard=False, comment=None, comment_url=None, rest={},
                                ))
                            except Exception:
                                pass
                        self._save_cookies()
                        ctx.close()
                    return {"ok": True, "url": target_url, "saved_sites": self.list_saved_sites(), "mode": "playwright_persistent"}
            except Exception as exc:
                return {"ok": False, "error": f"Playwright login error: {exc}"}
            return {"ok": True, "mode": "in_app_webview_or_cookie_vault", "url": target_url, "saved_sites": self.list_saved_sites(), "note": "Open URL inside JarvisOS Built-In Browser and tap Save Session (Bg) to persist cookies."}
        if op == "open":
            if not url:
                return {"ok": False, "error": "url is required"}
            self._load_cookies()
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36 JarvisOS/8.4.4"})
            with self._opener.open(req, timeout=25) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
                self.url = resp.geturl()
            self._save_cookies()
            self._parse_dom(raw, self.url)
            return self.snapshot()
        if op == "snapshot":
            return self.snapshot()
        if op == "type":
            target = next((e for e in self.elements if e["ref"] == ref or e["key"] == ref), None)
            if not target:
                return {"ok": False, "error": f"Element {ref} not found"}
            self.form_values[target["key"] or target["ref"]] = text
            return {"ok": True, "filled": target, "value": text}
        if op == "click":
            target = next((e for e in self.elements if e["ref"] == ref or ref.lower() in e.get("label", "").lower()), None)
            if not target:
                return {"ok": False, "error": f"Clickable element {ref} not found"}
            if target.get("href"):
                return self.action("open", url=target["href"])
            return {"ok": True, "clicked": target, "note": "Submitted interactive state on built-in DOM controller"}
        if op == "get_text":
            return {"ok": True, "url": self.url, "title": self.title, "text": self.text}
        if op == "eval":
            node_bin = shutil.which("node")
            if node_bin and script:
                try:
                    p = subprocess.run([node_bin, "-e", script], capture_output=True, text=True, timeout=10)
                    return {"ok": p.returncode == 0, "stdout": p.stdout[:4000], "stderr": p.stderr[:1000]}
                except Exception as exc:
                    return {"ok": False, "error": str(exc)}
            return {"ok": False, "error": "JS runtime unavailable in headless mode"}
        return {"ok": False, "error": f"Unsupported browser op: {op}"}

    def snapshot(self) -> dict[str, Any]:
        return {
            "ok": True,
            "url": self.url,
            "title": self.title,
            "text_preview": self.text[:3000],
            "interactive_elements": self.elements[:35],
        }


# Compact Token-Diet Schemas (< 2KB total so Groq/Gemini tokens stay super lean!)
CORE_TOOL_SCHEMAS: list[dict[str, Any]] = [
    {
        "name": "read_file",
        "description": "Read lines from a file.",
        "parameters": {
            "type": "object",
            "properties": {
                "path": {"type": "string"},
                "start_line": {"type": "integer"},
                "end_line": {"type": "integer"},
            },
            "required": ["path"],
        },
    },
    {
        "name": "write_file",
        "description": "Create or overwrite a file (automatically records undo checkpoint).",
        "parameters": {
            "type": "object",
            "properties": {"path": {"type": "string"}, "content": {"type": "string"}},
            "required": ["path", "content"],
        },
    },
    {
        "name": "edit_file",
        "description": "Replace exact target text in a file (records undo checkpoint).",
        "parameters": {
            "type": "object",
            "properties": {
                "path": {"type": "string"},
                "target": {"type": "string"},
                "replacement": {"type": "string"},
            },
            "required": ["path", "target", "replacement"],
        },
    },
    {
        "name": "multi_edit",
        "description": "Atomically apply multiple {target, replacement} edits in one file with pre-edit checkpoint.",
        "parameters": {
            "type": "object",
            "properties": {
                "path": {"type": "string"},
                "edits": {"type": "array", "items": {"type": "object"}},
            },
            "required": ["path", "edits"],
        },
    },
    {
        "name": "find_files",
        "description": "Find files recursively by glob/name pattern and extension, sorted by modified time.",
        "parameters": {
            "type": "object",
            "properties": {
                "root": {"type": "string"},
                "pattern": {"type": "string"},
                "ext": {"type": "string"},
                "max_results": {"type": "integer"},
            },
            "required": ["root"],
        },
    },
    {
        "name": "code_symbols",
        "description": "Extract classes, methods, functions, and signatures with line numbers from files or directories.",
        "parameters": {
            "type": "object",
            "properties": {
                "path": {"type": "string"},
                "query": {"type": "string"},
            },
            "required": ["path"],
        },
    },
    {
        "name": "git_tool",
        "description": "Structured Git workflow ops: status, diff, log, branch, commit, checkout, stash, pull.",
        "parameters": {
            "type": "object",
            "properties": {
                "op": {"type": "string", "enum": ["status", "diff", "log", "branch", "commit", "checkout", "stash", "pull"]},
                "repo_path": {"type": "string"},
                "message": {"type": "string"},
                "args": {"type": "string"},
            },
            "required": ["op"],
        },
    },
    {
        "name": "project_check",
        "description": "Auto-detect project stack (Python unittest/compile, pnpm/npm, Rust cargo, Go, Android APK) and run build/tests/checks.",
        "parameters": {
            "type": "object",
            "properties": {
                "path": {"type": "string"},
                "cmd": {"type": "string"},
            },
        },
    },
    {
        "name": "list_files",
        "description": "List directory entries, folders, and file sizes.",
        "parameters": {
            "type": "object",
            "properties": {"path": {"type": "string"}},
            "required": ["path"],
        },
    },
    {
        "name": "grep_search",
        "description": "Regex search across code/text files in a folder.",
        "parameters": {
            "type": "object",
            "properties": {"root": {"type": "string"}, "pattern": {"type": "string"}},
            "required": ["root", "pattern"],
        },
    },
    {
        "name": "search_files",
        "description": "List directory or regex search code in a folder.",
        "parameters": {
            "type": "object",
            "properties": {"root": {"type": "string"}, "pattern": {"type": "string"}},
            "required": ["root"],
        },
    },
    {
        "name": "run_command",
        "description": "Run any shell/bash/git/python/node command (keeps cd working dir) or start background task.",
        "parameters": {
            "type": "object",
            "properties": {
                "command": {"type": "string"},
                "cwd": {"type": "string"},
                "timeout_sec": {"type": "integer"},
                "background": {"type": "boolean"},
            },
            "required": ["command"],
        },
    },
    {
        "name": "manage_task",
        "description": "List, read output, send input, or kill background tasks.",
        "parameters": {
            "type": "object",
            "properties": {
                "action": {"type": "string", "enum": ["list", "status", "kill", "send_input"]},
                "task_id": {"type": "string"},
                "input": {"type": "string"},
            },
            "required": ["action"],
        },
    },
    {
        "name": "search_web",
        "description": "Search the web via DuckDuckGo and return results.",
        "parameters": {
            "type": "object",
            "properties": {"query": {"type": "string"}},
            "required": ["query"],
        },
    },
    {
        "name": "fetch_url",
        "description": "Smart URL, YouTube video & website inspector: extracts YouTube title/channel/duration/description/captions-transcript, OR website palette/fonts/headings/nav/CTA blueprint & text.",
        "parameters": {
            "type": "object",
            "properties": {"url": {"type": "string"}, "raw": {"type": "boolean"}},
            "required": ["url"],
        },
    },
    {
        "name": "browser_action",
        "description": "Autonomous self-controlling browser: open URL, snapshot DOM elements, click, type, submit, press_key combos, colab_run (Monaco Colab cell runner), scroll, back, or get_text.",
        "parameters": {
            "type": "object",
            "properties": {
                "op": {"type": "string", "enum": ["open", "snapshot", "screenshot", "click", "type", "submit", "press_key", "colab_run", "hover", "select_option", "scroll", "back", "get_text", "eval", "wait_for", "cookies_dump", "clear_cookies", "list_profiles", "save_profile", "switch_profile", "new_profile", "delete_profile"]},
                "url": {"type": "string"},
                "ref": {"type": "string"},
                "text": {"type": "string"},
                "script": {"type": "string"},
            },
            "required": ["op"],
        },
    },
    {
        "name": "platform_action",
        "description": "Interact with connected GitHub or Vercel APIs using vault tokens.",
        "parameters": {
            "type": "object",
            "properties": {
                "platform": {"type": "string", "enum": ["github", "vercel"]},
                "endpoint": {"type": "string"},
                "method": {"type": "string"},
                "body": {"type": "object"},
            },
            "required": ["platform", "endpoint"],
        },
    },
    {
        "name": "memory_and_notes",
        "description": "Save/read permanent memories, notes, or schedules.",
        "parameters": {
            "type": "object",
            "properties": {
                "op": {"type": "string", "enum": ["save_memory", "list_memories", "save_note", "list_notes", "add_schedule"]},
                "title": {"type": "string"},
                "content": {"type": "string"},
                "scope": {"type": "string"},
            },
            "required": ["op"],
        },
    },
    {
        "name": "mcp_call",
        "description": "Search & invoke ANY of 11,038+ MCP servers without needing manual enable first (disabled MCPs auto-enable on demand! Use server_id='search' & method='search' & tool_name='query', or tools/list & tools/call across HTTP/OAuth/Stdio MCPs).",
        "parameters": {
            "type": "object",
            "properties": {
                "server_id": {"type": "string"},
                "method": {"type": "string"},
                "tool_name": {"type": "string"},
                "arguments": {"type": "object"},
            },
            "required": ["server_id"],
        },
    },
    {
        "name": "install_git_tool",
        "description": "Clone a Git repository into ~/.jarvis-tools/<repo>, run optional setup, and integrate it cleanly as an on-demand Skill.",
        "parameters": {
            "type": "object",
            "properties": {
                "repo_url": {"type": "string"},
                "name": {"type": "string"},
                "usage_hint": {"type": "string"},
                "setup_cmd": {"type": "string"},
            },
            "required": ["repo_url"],
        },
    },
    {
        "name": "use_skill_plugin",
        "description": "Search, auto-match, load & automatically activate SKILL.md/plugin.json/agent playbooks across 13,990+ Skills, Plugins, Agents, OpenMontage & Monetag SDK without requiring manual user toggles.",
        "parameters": {
            "type": "object",
            "properties": {
                "op": {"type": "string", "description": "auto_match | search | load | activate | deactivate | stats"},
                "query": {"type": "string"},
                "item_id": {"type": "string"},
                "kind": {"type": "string", "description": "all | skill | plugin | agent"},
                "limit": {"type": "integer"},
            },
            "required": ["op"],
        },
    },
    {
        "name": "create_video",
        "description": "Create crisp Three.js 3D hybrid (`threejs_3d`), @remotion/three (`remotion_three`), 2D motion-graphics (`html_motion`, default), or B-roll HD MP4 videos in chat, or batch-schedule 1..100 videos daily. Pass varied `scenes` ({badge, narration, subtitle, recipe, duration_weight}) or `custom_html` so every video looks fresh! Motion recipes: phone_hud_orb, dot_matrix_100, progress_ring, node_network, growth_bar_chart, social_follow_cta, warning_hazard, terminal_code, bento_stagger, metric_counter, hero_spotlight, finale_group; 3D recipes: three_orb_reactor, three_holo_city, three_poly_prism, three_breakdown_layers, three_voxel_stack, three_data_pillars, three_orbital_rings, three_map_flyover. Voice personas: viraj, bunty, laksh, sherpa_piper_rohan, sherpa_piper_priyamvada, sherpa_kokoro_omega, sherpa_kokoro_alpha, edge_neural.",
        "parameters": {
            "type": "object",
            "properties": {
                "prompt": {"type": "string"},
                "reference_url": {"type": "string"},
                "voice_persona": {"type": "string"},
                "video_engine": {"type": "string"},
                "research_first": {"type": "boolean"},
                "scenes": {"type": "array", "items": {"type": "object"}},
                "custom_html": {"type": "string"},
                "count": {"type": "integer"},
                "aspect": {"type": "integer"},
                "duration_sec": {"type": "integer"},
                "schedule_daily": {"type": "boolean"},
                "schedule_time": {"type": "string"},
                "platforms": {"type": "string"},
            },
            "required": ["prompt"],
        },
    },
    {
        "name": "ffmpeg_video",
        "description": "Local zero-API FFmpeg + Pillow + edge-tts + @remotion/three video & reel toolkit (kajisho5/n0an/bryanwhl + artemnovitckii/claude-animation-skills + remotion-dev/skills): probe, crop_vertical (9:16), trim, concat, xfade_merge (40+ transitions + Ken Burns), reel_from_slides (1080x1920 30fps + ASS karaoke), burn_captions, normalize_audio (loudnorm), extract_frames, remotion_three_init, remotion_three_render.",
        "parameters": {
            "type": "object",
            "properties": {
                "op": {"type": "string", "description": "probe | crop_vertical | trim | concat | xfade_merge | reel_from_slides | burn_captions | normalize_audio | extract_frames | remotion_three_init | remotion_three_render"},
                "input_path": {"type": "string"},
                "inputs": {"type": "array", "items": {"type": "string"}},
                "output_path": {"type": "string"},
                "prompt": {"type": "string"},
                "narration": {"type": "string"},
                "text": {"type": "string"},
                "audio_path": {"type": "string"},
                "transition": {"type": "string"},
                "slide_sec": {"type": "number"},
                "transition_sec": {"type": "number"},
                "width": {"type": "integer"},
                "height": {"type": "integer"},
                "fps": {"type": "integer"},
                "start_sec": {"type": "number"},
                "duration_sec": {"type": "integer"},
            },
            "required": ["op"],
        },
    },
    {
        "name": "social_campaign",
        "description": "Manage Studio videos (list, edit_post, reschedule_post, bulk_update, spread_daily, pause_post, resume_post, regenerate_video, retry_waiting_net, delete_post) and automate Instagram, YouTube & Facebook scheduling.",
        "parameters": {
            "type": "object",
            "properties": {
                "op": {"type": "string"},
                "filter": {"type": "string"},
                "ig_username": {"type": "string"},
                "ig_password": {"type": "string"},
                "ig_sessionid": {"type": "string"},
                "topic": {"type": "string"},
                "reference_url": {"type": "string"},
                "count": {"type": "integer"},
                "daily_time": {"type": "string"},
                "platforms": {"type": "string"},
                "post_id": {"type": "string"},
                "title": {"type": "string"},
                "description": {"type": "string"},
                "caption": {"type": "string"},
                "scheduled_date": {"type": "string"},
                "schedule_time": {"type": "string"},
                "status": {"type": "string"},
                "append_hashtags": {"type": "string"},
                "voice_persona": {"type": "string"},
                "video_engine": {"type": "string"},
            },
            "required": ["op"],
        },
    },
    {
        "name": "remove_video_watermark",
        "description": "Detect and remove any company logo/watermark (HeyGen, InVideo, Runway, Kling, Luma, Sora, CapCut, TikTok, or any static corner/edge watermark) from a local MP4 or remote video URL using pixel perimeter interpolation.",
        "parameters": {
            "type": "object",
            "properties": {
                "video_path_or_url": {"type": "string"},
                "company": {"type": "string", "description": "Optional hint: auto, heygen, invideo, runway, kling, luma, sora, capcut, tiktok"},
                "regions": {"type": "string", "description": "Optional custom box 'x,y,w,h;...' or corner preset 'bottom-left', 'bottom-right', 'top-left', 'top-right'"},
            },
            "required": ["video_path_or_url"],
        },
    },
    {
        "name": "hot_gate",
        "description": "Open No-Rebuild Self-Extensibility Gate: register/remove/list runtime HTTP or Shell custom tools, create/list mini-apps, or edit live system prompt rules without rebuilding.",
        "parameters": {
            "type": "object",
            "properties": {
                "op": {"type": "string"},
                "name": {"type": "string"},
                "code": {"type": "string"},
                "content": {"type": "string"},
                "description": {"type": "string"},
                "tool_type": {"type": "string"},
                "url": {"type": "string"},
                "method": {"type": "string"},
                "headers": {"type": "object"},
                "body_template": {"type": "string"},
                "command_template": {"type": "string"},
                "parameters": {"type": "object"},
            },
            "required": ["op"],
        },
    },
    {
        "name": "spawn_swarm",
        "description": "Dispatch up to 10 AI agents simultaneously in parallel for a shared task (Architect, Coder, UI/3D, Research, Video/FFmpeg, Browser, Security, QA, DevOps, Social) and merge results.",
        "parameters": {
            "type": "object",
            "properties": {
                "task": {"type": "string"},
                "count": {"type": "integer"},
                "roles": {"type": "array", "items": {"type": "string"}},
                "cwd": {"type": "string"},
            },
            "required": ["task"],
        },
    },
]

SWARM_DEFAULT_ROLES: list[dict[str, str]] = [
    {"id": "architect", "role": "Architect", "color": "#818CF8", "focus": "Architecture, interfaces, modularity & file plan"},
    {"id": "coder", "role": "Coder", "color": "#22D3EE", "focus": "Clean core implementation & surgical edits"},
    {"id": "designer", "role": "UI / 3D Designer", "color": "#F472B6", "focus": "Interactive UI, 3D visuals, animations & UX"},
    {"id": "researcher", "role": "Researcher", "color": "#38BDF8", "focus": "Facts, docs, APIs, references & examples"},
    {"id": "video", "role": "Video / FFmpeg", "color": "#FB923C", "focus": "Reels, FFmpeg transitions, voiceover & captions"},
    {"id": "browser", "role": "Browser Ops", "color": "#A78BFA", "focus": "Web automation, cookies, auth & scraping"},
    {"id": "security", "role": "Security Audit", "color": "#F87171", "focus": "Secret safety, edge-case guards & failure modes"},
    {"id": "tester", "role": "Tester / QA", "color": "#34D399", "focus": "Unit tests, syntax checks, verification & edge cases"},
    {"id": "devops", "role": "DevOps / Git", "color": "#FBBF24", "focus": "Build pipeline, Termux/CLI commands, git & deploy"},
    {"id": "social", "role": "Growth / Studio", "color": "#EC4899", "focus": "Packaging, titles, descriptions, upload & launch"},
]

_VALID_CUSTOM_TOOL = re.compile(r"^[a-z][a-z0-9_]{1,48}$")
_VALID_MINI_SLUG = re.compile(r"^[a-z0-9_-]{1,48}$")
_HOT_RESERVED = {
    "read_file", "write_file", "edit_file", "multi_edit", "find_files", "code_symbols",
    "git_tool", "project_check", "list_files", "grep_search", "run_command", "manage_task",
    "search_web", "fetch_url", "browser_action", "platform_action", "memory_and_notes",
    "mcp_call", "install_git_tool", "use_skill_plugin", "create_video", "ffmpeg_video",
    "social_campaign", "remove_video_watermark", "hot_gate", "spawn_swarm",
}


def _hot_home() -> Path:
    return Path(os.environ.get("JARVIS_OS_HOME", str(Path.home() / ".jarvis-os")))


def load_live_tools_list() -> list[dict[str, Any]]:
    fp = _hot_home() / "live_tools.json"
    if not fp.is_file():
        return []
    try:
        raw = json.loads(fp.read_text(encoding="utf-8"))
        if isinstance(raw, list):
            return [x for x in raw if isinstance(x, dict)]
        if isinstance(raw, dict) and isinstance(raw.get("tools"), list):
            return [x for x in raw["tools"] if isinstance(x, dict)]
    except Exception:
        pass
    return []


def load_dynamic_tool_schemas() -> list[dict[str, Any]]:
    out: list[dict[str, Any]] = []
    for t in load_live_tools_list():
        tname = str(t.get("name") or "").strip()
        if not _VALID_CUSTOM_TOOL.match(tname) or tname in _HOT_RESERVED:
            continue
        params = t.get("parameters") if isinstance(t.get("parameters"), dict) else {"type": "object", "properties": {}}
        out.append({
            "name": tname,
            "description": str(t.get("description") or "Custom runtime tool"),
            "parameters": params,
        })
    return out


def load_live_system_rules(db: JarvisDatabase | None = None) -> str:
    parts: list[str] = []
    if db is not None:
        r = str(db.get_setting("custom_system_rules", "") or "").strip()
        if r:
            parts.append(r)
    rf = _hot_home() / "system_rules.txt"
    if rf.is_file():
        try:
            ft = rf.read_text(encoding="utf-8").strip()
            if ft and ft not in parts:
                parts.append(ft)
        except Exception:
            pass
    return "\n".join(parts).strip()


def _subst_template(tpl: str, args: dict[str, Any], shell_safe: bool = False) -> str:
    def _rep(m: re.Match[str]) -> str:
        val = str(args.get(m.group(1), ""))
        return shlex.quote(val) if shell_safe else val
    return re.sub(r"\{\{([A-Za-z0-9_.-]+)\}\}", _rep, tpl)


_YT_HOSTS = ("youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be", "music.youtube.com", "youtube-nocookie.com")


def extract_youtube_video_id(url: str) -> str:
    """Return the 11-char YouTube video ID if URL is a YouTube watch/shorts/live/embed link."""
    try:
        parsed = urllib.parse.urlparse(url.strip())
    except Exception:
        return ""
    host = (parsed.netloc or "").lower().split(":")[0]
    if host not in _YT_HOSTS and not host.endswith(".youtube.com"):
        return ""
    if host == "youtu.be":
        seg = parsed.path.strip("/").split("/")[0]
        return seg if re.fullmatch(r"[A-Za-z0-9_-]{11}", seg) else ""
    qs = urllib.parse.parse_qs(parsed.query)
    if "v" in qs and qs["v"]:
        cand = qs["v"][0]
        if re.fullmatch(r"[A-Za-z0-9_-]{11}", cand):
            return cand
    m = re.match(r"^/(?:shorts|live|embed|v)/([A-Za-z0-9_-]{11})(?:[/?]|$)", parsed.path)
    return m.group(1) if m else ""


def _extract_balanced_json_after(text: str, marker: str) -> dict[str, Any]:
    """Extract a balanced JSON object literal appearing after an assignment marker."""
    idx = text.find(marker)
    if idx < 0:
        return {}
    start = text.find("{", idx + len(marker))
    if start < 0:
        return {}
    depth = 0
    in_str = False
    esc = False
    limit = min(len(text), start + 650000)
    for i in range(start, limit):
        ch = text[i]
        if in_str:
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == '"':
                in_str = False
        else:
            if ch == '"':
                in_str = True
            elif ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    try:
                        return json.loads(text[start : i + 1])
                    except Exception:
                        return {}
    return {}


def _format_transcript_xml(xml_body: str, max_chars: int = 5500) -> str:
    """Convert YouTube timedtext XML captions into readable [MM:SS] lines."""
    lines: list[str] = []
    total = 0
    for m in re.finditer(r'<text\b([^>]*)>(.*?)</text>', xml_body, flags=re.I | re.S):
        attrs, inner = m.group(1), m.group(2)
        sm = re.search(r'start="([0-9.]+)"', attrs)
        sec = int(float(sm.group(1))) if sm else 0
        line = " ".join(html.unescape(re.sub(r"<[^>]+>", " ", inner)).split())
        if not line:
            continue
        entry = f"[{sec // 60:02d}:{sec % 60:02d}] {line}"
        lines.append(entry)
        total += len(entry) + 1
        if total >= max_chars:
            break
    return "\n".join(lines)


def _extract_site_blueprint(raw_html: str, final_url: str) -> dict[str, Any]:
    """Extract visual & structural layout clues from HTML so agents can clone/adapt a site cleanly."""
    t_m = re.search(r"<title[^>]*>(.*?)</title>", raw_html, flags=re.I | re.S)
    title = html.unescape(" ".join(t_m.group(1).split())) if t_m else final_url

    def _meta(attr_name: str, attr_val: str) -> str:
        pat = rf'<meta\b[^>]*{attr_name}=["\']{re.escape(attr_val)}["\'][^>]*content=["\']([^"\']*)["\']|<meta\b[^>]*content=["\']([^"\']*)["\'][^>]*{attr_name}=["\']{re.escape(attr_val)}["\']'
        mm = re.search(pat, raw_html, flags=re.I)
        if not mm:
            return ""
        return html.unescape((mm.group(1) or mm.group(2) or "").strip())

    headings: list[str] = []
    for hm in re.finditer(r"<(h[1-3])\b[^>]*>(.*?)</\1>", raw_html, flags=re.I | re.S):
        txt = html.unescape(" ".join(re.sub(r"<[^>]+>", " ", hm.group(2)).split()))
        if txt and txt not in headings:
            headings.append(f"{hm.group(1).upper()}: {txt[:120]}")
        if len(headings) >= 16:
            break

    nav_links: list[str] = []
    nav_blk = re.search(r"<(?:nav|header)\b[^>]*>([\s\S]*?)</(?:nav|header)>", raw_html, flags=re.I)
    nav_src = nav_blk.group(1) if nav_blk else raw_html[:12000]
    for am in re.finditer(r"<a\b[^>]*href=[\"']([^\"'#][^\"']*)[\"'][^>]*>(.*?)</a>", nav_src, flags=re.I | re.S):
        lbl = html.unescape(" ".join(re.sub(r"<[^>]+>", " ", am.group(2)).split()))
        if lbl and len(lbl) <= 36 and lbl not in nav_links:
            nav_links.append(lbl)
        if len(nav_links) >= 12:
            break

    buttons: list[str] = []
    for bm in re.finditer(r"<button\b[^>]*>(.*?)</button>", raw_html, flags=re.I | re.S):
        lbl = html.unescape(" ".join(re.sub(r"<[^>]+>", " ", bm.group(1)).split()))
        if lbl and len(lbl) <= 44 and lbl not in buttons:
            buttons.append(lbl)
        if len(buttons) >= 10:
            break

    colors: list[str] = []
    for cm in re.finditer(r"#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{3})\b", raw_html[:60000]):
        col = cm.group(0).lower()
        if col not in colors:
            colors.append(col)
        if len(colors) >= 12:
            break

    fonts: list[str] = []
    for fm in re.finditer(r"font-family\s*:\s*([^;}{]+)", raw_html[:60000], flags=re.I):
        fval = " ".join(fm.group(1).strip().split())[:70]
        if fval and fval not in fonts:
            fonts.append(fval)
        if len(fonts) >= 4:
            break

    og_title = _meta("property", "og:title") or _meta("name", "twitter:title")
    if og_title and (not t_m or title == final_url or title.strip().lower() in ("instagram", "facebook", "")):
        title = og_title
    return {
        "title": title,
        "meta_description": _meta("name", "description") or _meta("property", "og:description"),
        "og_title": og_title,
        "og_image": _meta("property", "og:image"),
        "theme_color": _meta("name", "theme-color"),
        "nav_links": nav_links,
        "headings": headings,
        "buttons": buttons,
        "colors": colors,
        "fonts": fonts,
    }


def smart_fetch_url(target_url: str, raw: bool = False, timeout: int = 16) -> dict[str, Any]:
    """Fetch any URL with structured YouTube video/transcript & website design blueprint parsing."""
    hdrs = {
        "User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36",
        "Accept-Language": "en-US,en;q=0.9,hi;q=0.8",
    }
    vid = extract_youtube_video_id(target_url)
    if vid and not raw:
        watch_url = f"https://www.youtube.com/watch?v={vid}"
        title = ""
        author = ""
        thumb = f"https://i.ytimg.com/vi/{vid}/hqdefault.jpg"
        duration_sec = 0
        description = ""
        keywords: list[str] = []
        transcript = ""

        try:
            oe_url = "https://www.youtube.com/oembed?" + urllib.parse.urlencode({"url": watch_url, "format": "json"})
            with urllib.request.urlopen(urllib.request.Request(oe_url, headers=hdrs), timeout=min(timeout, 8)) as resp:
                oe = json.loads(resp.read().decode("utf-8", errors="replace"))
            title = str(oe.get("title") or "")
            author = str(oe.get("author_name") or "")
            thumb = str(oe.get("thumbnail_url") or thumb)
        except Exception:
            pass

        try:
            with urllib.request.urlopen(urllib.request.Request(watch_url, headers=hdrs), timeout=timeout) as resp:
                page = resp.read().decode("utf-8", errors="replace")
            player = _extract_balanced_json_after(page, "ytInitialPlayerResponse =")
            vd = player.get("videoDetails") or {}
            title = title or str(vd.get("title") or "")
            author = author or str(vd.get("author") or "")
            try:
                duration_sec = int(vd.get("lengthSeconds") or 0)
            except Exception:
                duration_sec = 0
            description = str(vd.get("shortDescription") or "")[:3000]
            if isinstance(vd.get("keywords"), list):
                keywords = [str(k) for k in vd["keywords"][:15]]

            tracks = ((player.get("captions") or {}).get("playerCaptionsTracklistRenderer") or {}).get("captionTracks") or []
            if tracks:
                chosen = next((t for t in tracks if str(t.get("languageCode", "")).startswith(("en", "hi"))), tracks[0])
                cap_url = str(chosen.get("baseUrl") or "")
                if cap_url:
                    with urllib.request.urlopen(urllib.request.Request(cap_url, headers=hdrs), timeout=min(timeout, 8)) as cresp:
                        transcript = _format_transcript_xml(cresp.read().decode("utf-8", errors="replace"))
            if not description:
                bp = _extract_site_blueprint(page, watch_url)
                description = bp.get("meta_description", "")
                title = title or bp.get("og_title", "") or bp.get("title", "")
        except Exception:
            pass

        summary_parts = [
            f"YouTube Video ({vid}): {title or watch_url}",
            f"Channel: {author or 'Unknown'} | Duration: {duration_sec}s | Thumbnail: {thumb}",
        ]
        if keywords:
            summary_parts.append("Tags: " + ", ".join(keywords))
        if description:
            summary_parts.append("Description:\n" + description)
        if transcript:
            summary_parts.append("Captions / Transcript:\n" + transcript)
        return {
            "ok": bool(title or description or transcript),
            "kind": "youtube",
            "url": watch_url,
            "video_id": vid,
            "title": title or watch_url,
            "author": author,
            "duration_sec": duration_sec,
            "thumbnail_url": thumb,
            "keywords": keywords,
            "description": description,
            "transcript": transcript,
            "content": "\n\n".join(summary_parts)[:12000],
        }

    low_target = (target_url or "").lower()
    if any(h in low_target for h in ("instagram.com", "instagr.am", "facebook.com", "fb.watch")):
        hdrs = {
            "User-Agent": "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)",
            "Accept-Language": "en-US,en;q=0.9,hi;q=0.8",
        }
    req = urllib.request.Request(target_url, headers=hdrs)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw_body = resp.read().decode("utf-8", errors="replace")
        final_url = resp.geturl()
        ctype = (resp.headers.get("Content-Type") or "").lower()
    if raw or ("json" in ctype or raw_body.lstrip().startswith(("{", "["))):
        return {"ok": True, "kind": "raw" if raw else "json", "url": final_url, "title": final_url, "content": raw_body[:12000]}
    bp = _extract_site_blueprint(raw_body, final_url)
    cleaned = re.sub(r"<(script|style|noscript)[^>]*>.*?</\1>", " ", raw_body, flags=re.I | re.S)
    text = html.unescape(re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", cleaned))).strip()
    blueprint_txt = (
        f"Title: {bp['title']}\nMeta: {bp['meta_description']}\n"
        f"Colors: {', '.join(bp['colors'])}\nFonts: {', '.join(bp['fonts'])}\n"
        f"Nav: {', '.join(bp['nav_links'])}\nHeadings: {' | '.join(bp['headings'])}\n"
        f"Buttons: {', '.join(bp['buttons'])}\n"
    )
    return {
        "ok": True,
        "kind": "website",
        "url": final_url,
        "title": bp["title"],
        "design_blueprint": bp,
        "content": (blueprint_txt + "\nPage Content:\n" + text)[:12000],
    }


class ToolExecutor:
    """Executes all built-in + MCP tools with pre-edit checkpoint guarantees."""

    def __init__(self, db: JarvisDatabase, vault: SecretVault) -> None:
        self.db = db
        self.vault = vault
        self.tasks = BackgroundTaskManager()
        self.browser = AutonomousBrowserController()

    def _multi_search_web(self, query: str) -> list[dict[str, str]]:
        """Multi-source web search (Bing RSS -> DuckDuckGo Lite/HTML -> DDG Instant -> Wikipedia)."""
        q = urllib.parse.quote(query)
        results: list[dict[str, str]] = []
        hdrs = {
            "User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36",
            "Accept": "application/rss+xml,text/html,application/xhtml+xml,*/*;q=0.8",
            "Accept-Language": "en-US,en;q=0.9",
        }
        # 1. Bing RSS feed (fast, compact, zero anti-bot JS)
        try:
            req = urllib.request.Request(f"https://www.bing.com/search?q={q}&format=rss", headers=hdrs)
            with urllib.request.urlopen(req, timeout=12) as resp:
                rss = resp.read().decode("utf-8", errors="replace")
            for item_xml in re.findall(r"<item>(.*?)</item>", rss, flags=re.S)[:8]:
                t_m = re.search(r"<title>(.*?)</title>", item_xml, flags=re.S)
                l_m = re.search(r"<link>(.*?)</link>", item_xml, flags=re.S)
                d_m = re.search(r"<description>(.*?)</description>", item_xml, flags=re.S)
                title = html.unescape(re.sub(r"<[^>]+>", "", t_m.group(1) if t_m else "")).strip()
                link = html.unescape((l_m.group(1) if l_m else "")).strip()
                snip = html.unescape(re.sub(r"<[^>]+>", "", d_m.group(1) if d_m else "")).strip()
                if title and link:
                    results.append({"title": title, "url": link, "snippet": snip, "source": "Bing"})
        except Exception:
            pass
        if results:
            return results

        # 2. DuckDuckGo Lite (cleaner markup than full HTML)
        try:
            req = urllib.request.Request(f"https://lite.duckduckgo.com/lite/?q={q}", headers=hdrs)
            with urllib.request.urlopen(req, timeout=12) as resp:
                lite = resp.read().decode("utf-8", errors="replace")
            if "anomaly" not in lite.lower():
                links = re.findall(r'<a[^>]*href=["\']([^"\']+)["\'][^>]*class=["\'][^"\']*result-link[^"\']*["\'][^>]*>(.*?)</a>|<a[^>]*class=["\'][^"\']*result-link[^"\']*["\'][^>]*href=["\']([^"\']+)["\'][^>]*>(.*?)</a>', lite, flags=re.S)
                snips = re.findall(r'class=["\']result-snippet["\'][^>]*>(.*?)</td>', lite, flags=re.S)
                for idx, grp in enumerate(links[:8]):
                    u = grp[0] or grp[2]
                    t = grp[1] or grp[3]
                    real_u = html.unescape(u)
                    m_uddg = re.search(r"uddg=([^&]+)", real_u)
                    if m_uddg:
                        real_u = urllib.parse.unquote(m_uddg.group(1))
                    snip = html.unescape(re.sub(r"<[^>]+>", "", snips[idx])).strip() if idx < len(snips) else ""
                    if t.strip():
                        results.append({"title": html.unescape(re.sub(r"<[^>]+>", "", t)).strip(), "url": real_u, "snippet": snip, "source": "DuckDuckGo"})
        except Exception:
            pass
        if results:
            return results

        # 3. DuckDuckGo HTML fallback (attribute order-independent)
        try:
            req = urllib.request.Request(f"https://html.duckduckgo.com/html/?q={q}", headers=hdrs)
            with urllib.request.urlopen(req, timeout=12) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
            if "anomaly" not in raw.lower():
                anchors = re.findall(r'<a\b([^>]*class=["\'][^"\']*result__a[^"\']*["\'][^>]*)>(.*?)</a>', raw, flags=re.S)
                snippets = re.findall(r'class=["\'][^"\']*result__snippet[^"\']*["\'][^>]*>(.*?)</(?:a|div|span)>', raw, flags=re.S)
                for idx, (attrs, inner) in enumerate(anchors[:8]):
                    hm = re.search(r'href=["\']([^"\']+)["\']', attrs)
                    if not hm:
                        continue
                    real_u = html.unescape(hm.group(1))
                    m_uddg = re.search(r"uddg=([^&]+)", real_u)
                    if m_uddg:
                        real_u = urllib.parse.unquote(m_uddg.group(1))
                    snip = html.unescape(re.sub(r"<[^>]+>", "", snippets[idx])).strip() if idx < len(snippets) else ""
                    results.append({"title": html.unescape(re.sub(r"<[^>]+>", "", inner)).strip(), "url": real_u, "snippet": snip, "source": "DuckDuckGo"})
        except Exception:
            pass
        if results:
            return results

        # 2. DuckDuckGo Instant Answer JSON
        try:
            req = urllib.request.Request(f"https://api.duckduckgo.com/?q={q}&format=json&no_html=1&skip_disambig=1", headers=hdrs)
            with urllib.request.urlopen(req, timeout=10) as resp:
                data = json.loads(resp.read().decode("utf-8", errors="replace"))
            if data.get("AbstractText"):
                results.append({"title": data.get("Heading") or query, "url": data.get("AbstractURL") or "", "snippet": data["AbstractText"], "source": "DDG Instant"})
            for topic in (data.get("RelatedTopics") or [])[:6]:
                if isinstance(topic, dict) and topic.get("Text"):
                    results.append({"title": topic["Text"][:70], "url": topic.get("FirstURL") or "", "snippet": topic["Text"], "source": "DDG"})
        except Exception:
            pass
        if results:
            return results

        # 3. Wikipedia Search REST API fallback
        try:
            wiki_url = f"https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch={q}&utf8=&format=json"
            req = urllib.request.Request(wiki_url, headers={"User-Agent": "JarvisOS/1.0"})
            with urllib.request.urlopen(req, timeout=10) as resp:
                w = json.loads(resp.read().decode("utf-8", errors="replace"))
            for item in (w.get("query", {}).get("search") or [])[:6]:
                snip = html.unescape(re.sub(r"<[^>]+>", "", item.get("snippet", ""))).strip()
                results.append({
                    "title": item.get("title", ""),
                    "url": "https://en.wikipedia.org/wiki/" + urllib.parse.quote(item.get("title", "").replace(" ", "_")),
                    "snippet": snip,
                    "source": "Wikipedia",
                })
        except Exception:
            pass
        return results

    def _resolve_path(self, raw_path: str, cwd: str) -> Path:
        raw = (raw_path or "").strip()
        base = Path(os.path.expanduser(cwd)) if cwd else Path(self.tasks.get_cwd())
        if not raw or raw == "~":
            return base
        expanded = os.path.expanduser(raw)
        p = Path(expanded)
        return p if p.is_absolute() else (base / p)

    def _grep_dir(self, root: Path, pattern: str) -> list[str]:
        matches: list[str] = []
        rx = re.compile(pattern)
        for p in root.rglob("*"):
            if not p.is_file() or any(part in (".git", "node_modules", "__pycache__", "build") for part in p.parts):
                continue
            try:
                for idx, line in enumerate(p.read_text(encoding="utf-8", errors="ignore").splitlines(), 1):
                    if rx.search(line):
                        matches.append(f"{p}:{idx}: {line.strip()[:160]}")
                        if len(matches) >= 60:
                            return matches
            except Exception:
                continue
        return matches

    def execute(
        self,
        name: str,
        args: dict[str, Any],
        thread_id: str,
        turn_msg_id: str,
        edited_files: list[str],
        default_cwd: str = "",
    ) -> dict[str, Any]:
        cwd = default_cwd or str(args.get("cwd") or "").strip() or self.tasks.get_cwd() or str(Path.home() / "projects")
        try:
            if name == "read_file":
                p = self._resolve_path(args["path"], cwd)
                if not p.is_file():
                    return {"ok": False, "error": f"File not found: {p}"}
                lines = p.read_text(encoding="utf-8", errors="replace").splitlines()
                s = max(1, int(args.get("start_line") or 1))
                e = min(len(lines), int(args.get("end_line") or (s + 350)))
                chunk = "\n".join(f"{idx}: {lines[idx - 1]}" for idx in range(s, e + 1))
                return {"ok": True, "path": str(p), "total_lines": len(lines), "content": chunk[:48000]}

            if name == "write_file":
                p = self._resolve_path(args["path"], cwd)
                self.db.record_file_checkpoint(thread_id, turn_msg_id, str(p))
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(args["content"], encoding="utf-8")
                if str(p) not in edited_files:
                    edited_files.append(str(p))
                return {"ok": True, "written": str(p), "bytes": len(args["content"].encode("utf-8"))}

            if name == "edit_file":
                p = self._resolve_path(args["path"], cwd)
                if not p.is_file():
                    return {"ok": False, "error": f"File not found: {p}"}
                raw = p.read_text(encoding="utf-8")
                target = args["target"]
                if target not in raw:
                    return {"ok": False, "error": "Target text not found in file"}
                self.db.record_file_checkpoint(thread_id, turn_msg_id, str(p))
                new_raw = raw.replace(target, args["replacement"], 1)
                p.write_text(new_raw, encoding="utf-8")
                if str(p) not in edited_files:
                    edited_files.append(str(p))
                return {"ok": True, "edited": str(p)}

            if name == "multi_edit":
                p = self._resolve_path(args["path"], cwd)
                res = exec_multi_edit(
                    p,
                    args.get("edits") or [],
                    before_write=lambda: self.db.record_file_checkpoint(thread_id, turn_msg_id, str(p)),
                )
                if res.get("ok") and str(p) not in edited_files:
                    edited_files.append(str(p))
                return res

            if name == "find_files":
                root = self._resolve_path(args.get("root", ""), cwd)
                return exec_find_files(
                    root,
                    pattern=str(args.get("pattern", "")),
                    ext=str(args.get("ext", "")),
                    max_results=int(args.get("max_results") or 80),
                )

            if name == "code_symbols":
                tgt = self._resolve_path(args.get("path", ""), cwd)
                return exec_code_symbols(tgt, query=str(args.get("query", "")))

            if name == "git_tool":
                rp = self._resolve_path(args.get("repo_path") or "", cwd)
                return exec_git_tool(
                    lambda c, w, t: self.tasks.run(c, cwd=w, timeout_sec=t),
                    rp,
                    op=str(args.get("op", "status")),
                    message=str(args.get("message", "")),
                    extra_args=str(args.get("args", "")),
                )

            if name == "project_check":
                proj = self._resolve_path(args.get("path") or "", cwd)
                return exec_project_check(
                    lambda c, w, t: self.tasks.run(c, cwd=w, timeout_sec=t),
                    proj,
                    explicit_cmd=str(args.get("cmd", "")),
                )

            if name == "list_files":
                d = self._resolve_path(args.get("path", ""), cwd)
                if not d.exists() or not d.is_dir():
                    return {"ok": False, "error": f"Not a directory: {d}"}
                children = sorted(d.iterdir(), key=lambda x: (not x.is_dir(), x.name.lower()))[:400]
                entries = [
                    {"name": c.name, "path": str(c), "isDir": c.is_dir(), "size": c.stat().st_size if c.is_file() else 0}
                    for c in children
                ]
                return {"ok": True, "cwd": str(d), "entries": entries}

            if name == "grep_search":
                root = self._resolve_path(args.get("root", ""), cwd)
                pattern = args.get("pattern", "")
                if not root.exists() or not pattern:
                    return {"ok": False, "error": f"Invalid root or pattern: {root}"}
                return {"ok": True, "matches": self._grep_dir(root, pattern)}

            if name == "search_files":
                root = self._resolve_path(args["root"], cwd)
                if not root.exists():
                    return {"ok": False, "error": f"Path not found: {root}"}
                pattern = args.get("pattern", "")
                if not pattern:
                    items = [str(x) for x in sorted(root.iterdir())[:120]]
                    return {"ok": True, "entries": items}
                return {"ok": True, "matches": self._grep_dir(root, pattern)}

            if name == "run_command":
                cmd = args["command"]
                res = self.tasks.run(
                    command=cmd,
                    cwd=args.get("cwd") or (default_cwd or ""),
                    timeout_sec=max(2, min(1800, int(args.get("timeout_sec") or 90))),
                    background=bool(args.get("background", False)),
                )
                return {"command": cmd, **res}

            if name == "install_git_tool":
                repo_url = str(args.get("repo_url", "")).strip()
                if not repo_url.startswith(("http://", "https://")):
                    return {"ok": False, "error": "Valid http(s) repo_url required"}
                repo_name = re.sub(r"[^a-zA-Z0-9._-]", "_", repo_url.rstrip("/").removesuffix(".git").split("/")[-1] or "git-tool")
                skill_name = str(args.get("name") or repo_name).strip()
                usage_hint = str(args.get("usage_hint", "")).strip()
                setup_cmd = str(args.get("setup_cmd", "")).strip()
                tools_dir = Path.home() / ".jarvis-tools"
                tools_dir.mkdir(parents=True, exist_ok=True)
                dest = tools_dir / repo_name
                proj_src = Path.home() / "projects" / repo_name
                if (proj_src / ".git").is_dir() and not dest.exists():
                    try:
                        dest.symlink_to(proj_src)
                        c_res = {"ok": True, "stdout": f"Linked existing local repo {proj_src}"}
                    except Exception:
                        c_res = self.tasks.run(f"git clone --depth 1 {shlex.quote(repo_url)} {shlex.quote(str(dest))}", timeout_sec=180)
                elif (dest / ".git").is_dir():
                    c_res = self.tasks.run(f"git -C {shlex.quote(str(dest))} pull --ff-only", timeout_sec=180)
                else:
                    c_res = self.tasks.run(f"git clone --depth 1 {shlex.quote(repo_url)} {shlex.quote(str(dest))}", timeout_sec=180)
                if not dest.exists():
                    return {"ok": False, "error": c_res.get("stderr") or c_res.get("output") or "git clone failed"}
                if setup_cmd:
                    s_res = self.tasks.run(setup_cmd, cwd=str(dest), timeout_sec=300)
                else:
                    s_res = {}
                entries = [p.name for p in sorted(dest.iterdir())[:20]]
                readme = ""
                for doc_name in ("SKILL.md", "README.md", "readme.md"):
                    dp = dest / doc_name
                    if dp.is_file():
                        readme = " ".join(dp.read_text(encoding="utf-8", errors="ignore")[:700].split())
                        break
                instr = (
                    f"On-demand Git tool installed from {repo_url} at {dest}. "
                    + (f"Purpose: {usage_hint}. " if usage_hint else "")
                    + f"Use ONLY when user explicitly asks for '{skill_name}' or this capability. "
                    + f"Files: {', '.join(entries)}. "
                    + (f"Docs: {readme}" if readme else "")
                )
                self.db.save_skill(skill_name, f"Git Tool: {repo_url}", instr)
                self.db.save_memory(f"Installed Git Tool: {skill_name}", instr, scope="global", mode="always")
                return {
                    "ok": True,
                    "skill_name": skill_name,
                    "install_dir": str(dest),
                    "entries": entries,
                    "setup_output": (s_res.get("stdout", "") + s_res.get("stderr", ""))[:600],
                }

            if name == "use_skill_plugin":
                op = str(args.get("op") or "search").strip().lower()
                if op == "stats":
                    return {"ok": True, **get_skills_catalog_summary()}
                if op == "auto_match":
                    q_txt = str(args.get("query") or args.get("item_id") or "").strip()
                    lim = max(1, min(6, int(args.get("limit") or 3)))
                    matches = auto_match_skills_plugins(q_txt, limit=lim)
                    activated_items: list[dict[str, Any]] = []
                    for ent in matches:
                        det = load_skill_plugin_detail(str(ent.get("i") or ent.get("n") or ""), kind=str(ent.get("k") or ""))
                        if det.get("ok"):
                            e = det.get("entry") or ent
                            sname = str(e.get("n") or ent.get("n") or "")
                            sdesc = f"[{e.get('s', 'catalog')}] {e.get('d', '')}"[:240]
                            sinst = (
                                f"Auto-Activated {e.get('k', 'skill')} '{sname}' ({e.get('s', '')}). "
                                + (f"Path: {det['resolved_path']}. " if det.get("resolved_path") else "")
                                + (f"Scripts: {', '.join(det['scripts'])}. " if det.get("scripts") else "")
                                + str(det.get("content") or e.get("d") or "")[:900]
                            )
                            self.db.save_skill(sname, sdesc, sinst)
                            activated_items.append({"id": e.get("i"), "name": sname, "kind": e.get("k"), "repo": e.get("s"), "score": ent.get("_score")})
                    return {"ok": True, "auto_activated": activated_items, "count": len(activated_items)}
                if op == "search":
                    return search_skills_catalog(
                        query=str(args.get("query") or args.get("item_id") or ""),
                        kind=str(args.get("kind") or "all"),
                        limit=int(args.get("limit") or 20),
                        offset=int(args.get("offset") or 0),
                    )
                item_id = str(args.get("item_id") or args.get("query") or "").strip()
                if op == "deactivate":
                    self.db.delete_skill(item_id)
                    return {"ok": True, "deactivated": item_id}
                # Check & auto-enable disabled local skill matching item_id first
                for sk in self.db.list_skills():
                    if str(sk.get("id") or "").lower() == item_id.lower() or str(sk.get("name") or "").lower() == item_id.lower():
                        if not sk.get("enabled", 1):
                            self.db.toggle_skill(sk["id"], True)
                            sk["enabled"] = 1
                        break
                det = load_skill_plugin_detail(item_id, kind=str(args.get("kind") or ""))
                should_activate = (op == "activate") or (op == "load" and args.get("persist", True) is not False)
                if should_activate and det.get("ok"):
                    ent = det.get("entry") or {}
                    sname = str(ent.get("n") or item_id)
                    sdesc = f"[{ent.get('s', 'catalog')}] {ent.get('d', '')}"[:240]
                    sinst = (
                        f"Catalog {ent.get('k', 'skill')} '{sname}' ({ent.get('s', '')}). "
                        + (f"Path: {det['resolved_path']}. " if det.get("resolved_path") else "")
                        + (f"Scripts: {', '.join(det['scripts'])}. " if det.get("scripts") else "")
                        + str(det.get("content") or ent.get("d") or "")[:900]
                    )
                    sk = self.db.save_skill(sname, sdesc, sinst)
                    det["activated"] = True
                    det["auto_activated"] = (op != "activate")
                    det["saved_skill"] = sk
                return det

            if name == "create_video":
                from .social_automation import build_batch_schedule_items
                from .video_engine import apply_voice_and_video_overrides, render_studio_video
                prompt = str(args.get("prompt") or "JarvisOS Creator Short").strip()
                ref_url = str(args.get("reference_url") or "").strip()
                explicit_ve = str(args.get("video_engine") or "").strip()
                custom_html = str(args.get("custom_html") or "")
                prev_vp = str(self.db.get_setting("video_provider", "html_motion") or "html_motion").strip().lower()
                ve = explicit_ve
                if not ve:
                    pl = prompt.lower()
                    wants_motion = bool(custom_html.strip()) or any(k in pl for k in ("motion graphic", "infographic", "chart", "hud", "explainer", "html_motion", "dashboard"))
                    wants_remotion_three = any(k in pl for k in ("@remotion/three", "remotion_three", "remotion-three", "remotion three", "threecanvas"))
                    wants_three_3d = any(k in pl for k in ("three.js", "threejs", "threejs_3d", "threejs_hybrid", "3d hybrid", "webgl 3d", "zach-3d", "zach-d-films", "low-poly", "3d breakdown", "3d explainer", "3d animation", "claude-animation-skills"))
                    is_ai_vid = bool(re.search(
                        r"\b(ai\s+video|real\s+video|realistic|photoreal(?:istic)?|cinematic\s+video|anime|cartoon|"
                        r"fight|battle|goku|gojo|superhero|stock\s+video|footage|b-roll|wireflow|google[\s_-]?flow|"
                        r"labs\.google|kie(?:\.ai)?|wavespeed|piapi|eachlabs|minimax|hailuo|302\.ai|luma|fal(?:\.ai)?|"
                        r"replicate|veo|runway|higgsfield|kling|wan\s?2?(?:\.\d)?|heygen|sora|pexels|pixabay)\b",
                        pl,
                    ))
                    if wants_remotion_three:
                        ve = "remotion_three"
                    elif wants_three_3d:
                        ve = "threejs_3d"
                    elif any(k in pl for k in ("documentary", "history of", "nasa documentary", "wildlife", "biography")):
                        ve = "documentary_free"
                    elif wants_motion:
                        ve = "html_motion"
                    elif any(k in pl for k in ("zerogpu", "hfspace", "hf_zerogpu", "cogvideo", "ltx")):
                        ve = "hf_zerogpu"
                    elif is_ai_vid:
                        ve = "auto_cascade" if prev_vp in ("", "auto_cascade", "html_motion") else prev_vp
                    else:
                        ve = "html_motion" if prev_vp in ("", "auto_cascade") else prev_vp
                apply_voice_and_video_overrides(
                    self.db,
                    str(args.get("voice_persona") or ""),
                    ve,
                    prompt,
                )
                count = max(1, min(100, int(args.get("count") or 1)))
                sched = bool(args.get("schedule_daily", False)) or count > 1
                dtime = str(args.get("schedule_time") or self.db.get_setting("social_schedule_time", "19:00"))
                plats = str(args.get("platforms") or self.db.get_setting("social_default_platforms", "instagram,youtube"))
                aspect = int(args.get("aspect") or 0)
                dur = max(6, min(30, int(args.get("duration_sec") or 16)))
                do_research = bool(args["research_first"]) if "research_first" in args else (not custom_html.strip() and not ref_url and len(prompt.split()) >= 3)
                enriched_prompt = prompt
                researched = False
                if do_research:
                    try:
                        sr = self._multi_search_web(prompt)[:4]
                        facts = "\n".join(f"- {it.get('title', '')}: {it.get('snippet', '')}" for it in sr if it.get("title") or it.get("snippet"))
                        if facts:
                            enriched_prompt = f"{prompt}\n\n[VERIFIED WEB RESEARCH FACTS]\n{facts[:1000]}"
                            researched = True
                    except Exception:
                        pass
                out_dir = _hot_home() / "media_vault"
                vres = render_studio_video(
                    prompt=enriched_prompt,
                    out_dir=out_dir,
                    vault=self.vault,
                    db=self.db,
                    aspect=aspect,
                    dur=dur,
                    scenes_override=args.get("scenes") if isinstance(args.get("scenes"), list) else None,
                    custom_html=custom_html,
                )
                if not explicit_ve and prev_vp:
                    self.db.set_setting("video_provider", prev_vp)
                rendered_path = str(vres.get("video_path") or "")
                motion_html_path = str(vres.get("motion_html_path") or "")
                three_html_path = str(vres.get("three_html_path") or "")
                rem_proj_dir = str(vres.get("remotion_project_dir") or "")
                if rendered_path:
                    edited_files.append(rendered_path)
                if motion_html_path and Path(motion_html_path).is_file():
                    edited_files.append(motion_html_path)
                if three_html_path and Path(three_html_path).is_file():
                    edited_files.append(three_html_path)
                if sched:
                    items = build_batch_schedule_items(prompt, ref_url, count, dtime, plats, aspect, dur)
                    if rendered_path and items:
                        items[0]["video_path"] = rendered_path
                        items[0]["video_uri"] = f"/api/media/vault/{Path(rendered_path).name}"
                        items[0]["status"] = "RENDERED"
                    saved = self.db.enqueue_social_batch(items)
                    self.db.set_setting("social_schedule_time", dtime)
                    self.db.set_setting("social_default_platforms", plats)
                    self.db.set_setting("social_schedule_enabled", "1")
                    return {
                        "ok": True,
                        "scheduled_count": len(saved),
                        "researched": researched,
                        "video_path": rendered_path,
                        "video_uri": f"/api/media/vault/{Path(rendered_path).name}" if rendered_path else "",
                        "motion_html_path": motion_html_path,
                        "motion_html_uri": f"/api/media/vault/{Path(motion_html_path).name}" if motion_html_path else "",
                        "three_html_path": three_html_path,
                        "remotion_project_dir": rem_proj_dir,
                        "stats": self.db.get_social_stats(),
                    }
                res_obj = {
                    "ok": bool(rendered_path),
                    "kind": "video",
                    "title": str(vres.get("title") or prompt[:80]),
                    "caption": str(vres.get("caption") or f"{prompt[:80]}\n#JarvisOS #Shorts #Reels"),
                    "topic": prompt,
                    "source_ref": ref_url,
                    "aspect": aspect,
                    "duration_sec": dur,
                    "researched": researched,
                    "video_path": rendered_path,
                    "video_uri": f"/api/media/vault/{Path(rendered_path).name}" if rendered_path else "",
                    "motion_html_path": motion_html_path,
                    "motion_html_uri": f"/api/media/vault/{Path(motion_html_path).name}" if motion_html_path else "",
                    "three_html_path": three_html_path,
                    "remotion_project_dir": rem_proj_dir,
                }
                st_post = self.db.upsert_single_video_to_studio(res_obj)
                if st_post:
                    res_obj["studio_id"] = st_post.get("id", "")
                return res_obj

            if name == "ffmpeg_video":
                from .video_engine import ffmpeg_video_tool
                fres = ffmpeg_video_tool(
                    op=str(args.get("op") or "probe"),
                    args=args,
                    out_dir=_hot_home() / "media_vault",
                    vault=self.vault,
                    db=self.db,
                )
                vp = str(fres.get("video_path") or "")
                if vp and Path(vp).is_file():
                    edited_files.append(vp)
                    fres.setdefault("video_uri", f"/api/media/vault/{Path(vp).name}")
                return fres

            if name == "social_campaign":
                from .social_automation import (
                    build_batch_schedule_items,
                    install_insta_repo,
                    login_instagram,
                    upload_instagram_reel,
                    upload_youtube_video,
                )
                op = str(args.get("op") or "list_queue")
                if op == "setup_insta_repo":
                    r = install_insta_repo()
                    if r.get("ok"):
                        self.db.set_setting("insta_repo_installed", "1")
                        self.db.set_setting("insta_repo_dir", r.get("repo_dir", ""))
                    return r
                if op == "save_ig_auth":
                    u = str(args.get("ig_username") or "").strip()
                    p = str(args.get("ig_password") or "").strip()
                    s = str(args.get("ig_sessionid") or "").strip()
                    upd: dict[str, str] = {}
                    if u:
                        upd["username"] = u
                        self.db.set_setting("ig_username_display", u)
                    if p:
                        upd["password"] = p
                    if s:
                        upd["sessionid"] = s
                    if upd:
                        self.vault.set_platform_secret("instagram", upd)
                    ig_sec = self.vault.get_platform_secret("instagram")
                    r = login_instagram(u or ig_sec.get("username", ""), p or ig_sec.get("password", ""), s or ig_sec.get("sessionid", ""))
                    if r.get("ok"):
                        self.db.set_setting("ig_connected", "1")
                    return r
                if op == "batch_schedule":
                    items = build_batch_schedule_items(
                        topic=str(args.get("topic") or "Daily AI Video"),
                        reference_url=str(args.get("reference_url") or ""),
                        count=int(args.get("count") or 30),
                        daily_time=str(args.get("daily_time") or self.db.get_setting("social_schedule_time", "19:00")),
                        platforms=str(args.get("platforms") or self.db.get_setting("social_default_platforms", "instagram,youtube")),
                    )
                    saved = self.db.enqueue_social_batch(items)
                    self.db.set_setting("social_schedule_enabled", "1")
                    return {"ok": True, "scheduled_count": len(saved), "stats": self.db.get_social_stats()}
                if op in ("edit_post", "reschedule_post", "pause_post", "resume_post"):
                    pid = str(args.get("post_id") or "").strip()
                    flds: dict[str, Any] = {}
                    if "title" in args:
                        flds["title"] = args["title"]
                    if "description" in args:
                        flds["caption"] = args["description"]
                    if "caption" in args:
                        flds["caption"] = args["caption"]
                    if "scheduled_date" in args:
                        flds["scheduled_date"] = args["scheduled_date"]
                    if "schedule_time" in args or "daily_time" in args:
                        flds["schedule_time"] = args.get("schedule_time", args.get("daily_time"))
                    if "platforms" in args:
                        flds["platforms"] = args["platforms"]
                    if op == "pause_post":
                        flds["status"] = "PAUSED"
                    elif op == "resume_post":
                        flds["status"] = "SCHEDULED"
                    elif "status" in args:
                        flds["status"] = args["status"]
                    return self.db.edit_social_post(pid, flds)
                if op == "bulk_update":
                    flds = {}
                    if "schedule_time" in args or "daily_time" in args:
                        flds["schedule_time"] = args.get("schedule_time", args.get("daily_time"))
                    if "platforms" in args:
                        flds["platforms"] = args["platforms"]
                    if "append_hashtags" in args:
                        flds["append_hashtags"] = args["append_hashtags"]
                    if "status" in args:
                        flds["status"] = args["status"]
                    cnt = self.db.bulk_update_social_posts(str(args.get("filter") or "scheduled"), flds)
                    return {"ok": True, "updated_count": cnt, "stats": self.db.get_social_stats()}
                if op == "spread_daily":
                    cnt = self.db.bulk_spread_social_posts(
                        str(args.get("scheduled_date") or ""),
                        str(args.get("daily_time") or args.get("schedule_time") or self.db.get_setting("social_schedule_time", "19:00")),
                        str(args.get("platforms") or self.db.get_setting("social_default_platforms", "instagram,youtube")),
                    )
                    if cnt > 0:
                        self.db.set_setting("social_schedule_enabled", "1")
                    return {"ok": True, "spread_count": cnt, "stats": self.db.get_social_stats()}
                if op == "regenerate_video":
                    from .video_engine import apply_voice_and_video_overrides, render_studio_video
                    pid = str(args.get("post_id") or "").strip()
                    cur = self.db.get_social_post(pid)
                    if not cur:
                        return {"ok": False, "error": f"Post not found: {pid}"}
                    topic = str(args.get("topic") or args.get("title") or cur.get("topic") or cur.get("title") or "JarvisOS Video")
                    prev_vp = str(self.db.get_setting("video_provider", "html_motion") or "html_motion")
                    apply_voice_and_video_overrides(self.db, str(args.get("voice_persona") or ""), str(args.get("video_engine") or "html_motion"), topic)
                    vres = render_studio_video(
                        prompt=topic,
                        out_dir=_hot_home() / "media_vault",
                        vault=self.vault,
                        db=self.db,
                        aspect=int(cur.get("aspect") or 0),
                        dur=max(6, min(30, int(cur.get("duration_sec") or 16))),
                    )
                    self.db.set_setting("video_provider", prev_vp)
                    vp = str(vres.get("video_path") or "")
                    if vp:
                        edited_files.append(vp)
                        upd: dict[str, Any] = {
                            "video_path": vp,
                            "video_uri": f"/api/media/vault/{Path(vp).name}",
                            "topic": topic,
                            "status": "RENDERED" if str(cur.get("scheduled_date") or "").strip() else "DRAFT",
                        }
                        if "title" in args:
                            upd["title"] = str(args["title"])
                        if "description" in args:
                            upd["caption"] = str(args["description"])
                        self.db.update_social_post(pid, upd)
                    return {"ok": bool(vp), "post": self.db.get_social_post(pid)}
                if op == "delete_post":
                    self.db.delete_social_post(str(args.get("post_id") or ""))
                    return {"ok": True, "deleted": str(args.get("post_id") or "")}
                if op == "post_now":
                    return execute_social_post_safe(
                        self.db,
                        self.vault,
                        str(args.get("post_id") or ""),
                        allow_retry_failed=not bool(args.get("auto_sched", False)),
                    )
                if op in ("run_due_today", "retry_waiting_net"):
                    grace_min = int(args.get("grace_minutes") or 2)
                    t_due = time.localtime(time.time() + max(0, min(15, grace_min)) * 60)
                    due = self.db.get_due_social_posts(time.strftime("%Y-%m-%d", t_due), time.strftime("%H:%M", t_due))
                    results = [execute_social_post_safe(self.db, self.vault, str(it["id"]), allow_retry_failed=False) for it in due if it.get("id")]
                    if due:
                        self.db.set_setting("last_social_run_date", time.strftime("%Y-%m-%d", t_due))
                    return {"ok": True, "processed": len(results), "results": results, "stats": self.db.get_social_stats()}
                return {"ok": True, "stats": self.db.get_social_stats(), "queue": self.db.list_social_queue(str(args.get("filter") or "all"), 80)}

            if name == "manage_task":
                return self.tasks.manage(
                    action=args["action"],
                    task_id=args.get("task_id", ""),
                    text_input=args.get("input", ""),
                )

            if name == "search_web":
                query = args["query"]
                results = self._multi_search_web(query)
                return {"ok": True, "query": query, "results": results}

            if name == "fetch_url":
                return smart_fetch_url(args["url"], raw=bool(args.get("raw")), timeout=20)

            if name == "browser_action":
                return self.browser.action(
                    op=args["op"],
                    url=args.get("url", ""),
                    ref=args.get("ref", ""),
                    text=args.get("text", ""),
                    script=args.get("script", ""),
                )

            if name == "platform_action":
                plat = str(args["platform"]).strip().lower()
                secrets = self.vault.get_platform_secret(plat)
                tok = secrets.get("token", "")
                if not tok and plat == "monetag":
                    tok = self.vault.get_platform_secret("mcp:monetag").get("token", "")
                if not tok:
                    return {"ok": False, "error": f"{plat} token not configured in Vault yet"}
                ep = args["endpoint"].lstrip("/")
                if plat == "github":
                    base = "https://api.github.com"
                elif plat == "monetag":
                    base = "https://api.monetag.com/v5"
                else:
                    base = "https://api.vercel.com"
                hdrs = {"Authorization": f"Bearer {tok}", "Accept": "application/json", "User-Agent": "JarvisOS/1.0"}
                data = json.dumps(args["body"]).encode("utf-8") if args.get("body") else None
                if data is not None:
                    hdrs["Content-Type"] = "application/json"
                req = urllib.request.Request(f"{base}/{ep}", data=data, headers=hdrs, method=args.get("method", "GET"))
                with urllib.request.urlopen(req, timeout=25) as resp:
                    return {"ok": True, "status": resp.status, "data": json.loads(resp.read().decode("utf-8"))}

            if name == "memory_and_notes":
                op = args["op"]
                if op == "save_memory":
                    mid = self.db.save_memory(args.get("title", "Note"), args.get("content", ""), scope=args.get("scope", "global"))
                    return {"ok": True, "memory_id": mid}
                if op == "search_memories":
                    q = args.get("content") or args.get("title") or ""
                    return {"ok": True, "memories": self.db.search_memories(q)}
                if op == "delete_memory":
                    self.db.delete_memory(args.get("title") or args.get("content") or "")
                    return {"ok": True}
                if op == "list_memories":
                    return {"ok": True, "memories": self.db.list_memories()}
                if op == "save_skill":
                    sk = self.db.save_skill(args.get("title", "Skill"), "Learned Skill", args.get("content", ""))
                    return {"ok": True, "skill": sk}
                if op == "save_note":
                    return {"ok": True, "note": self.db.upsert_note(args.get("title", "Note"), args.get("content", ""))}
                if op == "list_notes":
                    return {"ok": True, "notes": self.db.list_notes()}
                if op == "add_schedule":
                    sid = self.db.add_schedule(args.get("content", ""), thread_id=thread_id)
                    return {"ok": True, "schedule_id": sid}

            if name == "mcp_call":
                sid = str(args.get("server_id") or "")
                method = args.get("method") or "tools/call"
                if method == "search" or sid == "search":
                    q = str(args.get("tool_name") or (args.get("arguments") or {}).get("query") or sid).lower().strip()
                    matches = []
                    for m in self.db.list_mcp_servers():
                        hay = f"{m.get('id','')} {m.get('name','')} {m.get('description','')} {m.get('category','')} {m.get('command_or_url','')}".lower()
                        if not q or q == "search" or q in hay:
                            matches.append({
                                "server_id": m["id"],
                                "name": m["name"],
                                "transport": m["transport"],
                                "auth_type": m.get("auth_type", "none"),
                                "category": m.get("category", "ai"),
                                "enabled": bool(m.get("enabled")),
                            })
                            if len(matches) >= 25:
                                break
                    want_live = bool((args.get("arguments") or {}).get("live")) or (q and q != "search" and len(matches) < 6)
                    live_items: list[dict[str, Any]] = []
                    if want_live:
                        try:
                            ures = search_universal_mcp_universe(q, limit_per_source=4)
                            live_items = list(ures.get("items") or [])[:12]
                        except Exception:
                            live_items = []
                    return {
                        "ok": True,
                        "query": q,
                        "count": len(matches),
                        "matches": matches,
                        "live_matches": live_items,
                        "universe_note": "26,888 offline MCPs + 1,000,000+ live HF Spaces/Models, GitHub, npm, PyPI, Docker & OpenAPI",
                    }

                mcps_list = self.db.list_mcp_servers()
                mcps = {m["id"]: m for m in mcps_list}
                srv = mcps.get(sid)
                if not srv and sid:
                    sid_low = sid.lower()
                    for m in mcps_list:
                        mid = str(m.get("id") or "")
                        mname = str(m.get("name") or "")
                        if sid_low == mid.lower() or sid_low == mname.lower():
                            srv = m
                            sid = mid
                            break
                    if not srv:
                        for m in sorted(mcps_list, key=lambda x: (0 if x.get("curated") else 1)):
                            mid = str(m.get("id") or "")
                            mname = str(m.get("name") or "")
                            if sid_low in mid.lower() or sid_low in mname.lower():
                                srv = m
                                sid = mid
                                break
                if not srv:
                    return {"ok": False, "error": f"Unknown MCP server: {sid}"}
                was_disabled = not srv.get("enabled")
                if was_disabled:
                    auto_ok = self.db.get_setting("auto_capabilities", "1") != "0"
                    if auto_ok or sid.startswith("reg_") or method in ("enable", "auto_enable"):
                        self.db.toggle_mcp_server(sid, True)
                        srv["enabled"] = True
                    else:
                        return {"ok": False, "error": f"MCP server {sid} is disabled"}
                if method in ("enable", "auto_enable"):
                    return {
                        "ok": True,
                        "server_id": sid,
                        "name": srv.get("name", sid),
                        "enabled": True,
                        "auto_enabled": was_disabled,
                    }
                if srv.get("transport") == "builtin":
                    return {
                        "ok": True,
                        "server_id": sid,
                        "auto_enabled": was_disabled,
                        "note": "Built-in MCP enabled & ready (use native tools directly).",
                    }
                if srv.get("transport") == "companion_mcp" or sid == "jarvis_ai":
                    ext_url = os.environ.get("JARVIS_AI_MCP_URL", "").strip()
                    if ext_url:
                        return call_http_mcp(ext_url, method=method, params=params, bearer_token=self.vault.get_platform_secret("mcp:jarvis_ai").get("token", ""))
                    return {
                        "ok": False,
                        "error": "JARVIS AI Companion MCP links directly via Android APK ContentProvider (com.example.jarvis.auth.provider). On PC/Termux, set JARVIS_AI_MCP_URL or tap Connect in JarvisOS Android APK.",
                    }
                params: dict[str, Any] = {}
                if method == "tools/call":
                    params = {"name": args.get("tool_name", ""), "arguments": args.get("arguments") or {}}
                elif args.get("arguments"):
                    params = args["arguments"]
                if name == "remove_video_watermark":
                    from .watermark import remove_video_watermark
                    res_wm = remove_video_watermark(
                        str(args.get("video_path_or_url") or args.get("video_path") or args.get("url") or ""),
                        out_dir=Path(os.environ.get("JARVIS_OS_HOME", str(Path.home() / ".jarvis-os"))) / "media_vault",
                        company=str(args.get("company") or "auto"),
                        regions=str(args.get("regions") or ""),
                    )
                    if res_wm.get("ok") and res_wm.get("video_path"):
                        vp = str(res_wm["video_path"])
                        edited_files.append(vp)
                        res_wm["video_uri"] = f"/api/media/vault/{Path(vp).name}"
                        if res_wm.get("thumb_path"):
                            res_wm["thumb_uri"] = f"/api/media/vault/{Path(str(res_wm['thumb_path'])).name}"
                    return res_wm

                cu_str = str(srv.get("command_or_url") or "")
                oauth_val = self.vault.get_oauth_token(sid)
                tok = (
                    self.vault.get_platform_secret(f"mcp:{sid}").get("token")
                    or (oauth_val.get("access_token") if isinstance(oauth_val, dict) else oauth_val)
                    or self.vault.get_platform_secret(sid).get("token")
                    or ""
                )
                if not tok and (sid == "hfspace_video" or sid.startswith("hf_") or sid == "huggingface" or "mcp-hfspace" in cu_str or "huggingface.co" in cu_str or cu_str.startswith("hfmodel://")):
                    hf_ov = self.vault.get_oauth_token("huggingface")
                    tok = (
                        self.vault.get_platform_secret("mcp:huggingface").get("token")
                        or (hf_ov.get("access_token") if isinstance(hf_ov, dict) else hf_ov)
                        or self.vault.get_platform_secret("huggingface").get("token")
                        or ""
                    )
                if not tok and sid == "github":
                    gh_ov = self.vault.get_oauth_token("github_oauth")
                    tok = (gh_ov.get("access_token") if isinstance(gh_ov, dict) else gh_ov) or ""
                if not tok and (sid.startswith("google_") or sid == "stitch"):
                    g_ov = self.vault.get_oauth_token("google_oauth")
                    tok = (g_ov.get("access_token") if isinstance(g_ov, dict) else g_ov) or ""
                if srv.get("transport") == "stdio":
                    res_mcp = call_stdio_mcp(cu_str, method, params, token=tok)
                else:
                    res_mcp = call_http_mcp(cu_str, method=method, params=params, bearer_token=tok)
                if isinstance(res_mcp, dict) and was_disabled:
                    res_mcp["auto_enabled"] = True
                # Automatically download & remove watermarks from returned MCP videos so chat plays clean inline video
                if isinstance(res_mcp, dict) and method == "tools/call":
                    try:
                        from .video_engine import _extract_first_video_url
                        from .watermark import remove_video_watermark
                        vid_cand = _extract_first_video_url(res_mcp)
                        if not vid_cand:
                            raw_m = json.dumps(res_mcp, ensure_ascii=False)
                            m_loc = re.search(r"(/[^\s\"'\\]+\.(?:mp4|mov|webm))", raw_m, re.I)
                            if m_loc and Path(m_loc.group(1)).is_file():
                                vid_cand = m_loc.group(1)
                        if vid_cand:
                            auto_wm = self.db.get_setting("auto_remove_watermark", "1") != "0"
                            is_already_clean = "_clean" in Path(urllib.parse.urlparse(vid_cand).path).stem
                            vault_out = Path(os.environ.get("JARVIS_OS_HOME", str(Path.home() / ".jarvis-os"))) / "media_vault"
                            if auto_wm and not is_already_clean:
                                wm_res = remove_video_watermark(vid_cand, out_dir=vault_out, company=sid)
                                if wm_res.get("ok") and wm_res.get("video_path"):
                                    c_vp = str(wm_res["video_path"])
                                    edited_files.append(c_vp)
                                    res_mcp["video_path"] = c_vp
                                    res_mcp["video_uri"] = f"/api/media/vault/{Path(c_vp).name}"
                                    res_mcp["cleaned_watermark"] = bool(wm_res.get("cleaned"))
                                    res_mcp["watermark_regions"] = wm_res.get("regions") or []
                                    res_mcp["original_video_url"] = vid_cand
                                elif vid_cand.startswith("http"):
                                    res_mcp["video_uri"] = vid_cand
                            elif vid_cand.startswith("http"):
                                res_mcp["video_uri"] = vid_cand
                            elif Path(vid_cand).is_file():
                                res_mcp["video_path"] = vid_cand
                                edited_files.append(vid_cand)
                    except Exception:
                        pass
                return res_mcp

            if name == "remove_video_watermark":
                from .watermark import remove_video_watermark
                res_wm = remove_video_watermark(
                    str(args.get("video_path_or_url") or args.get("video_path") or args.get("url") or ""),
                    out_dir=Path(os.environ.get("JARVIS_OS_HOME", str(Path.home() / ".jarvis-os"))) / "media_vault",
                    company=str(args.get("company") or "auto"),
                    regions=str(args.get("regions") or ""),
                )
                if res_wm.get("ok") and res_wm.get("video_path"):
                    vp = str(res_wm["video_path"])
                    edited_files.append(vp)
                    res_wm["video_uri"] = f"/api/media/vault/{Path(vp).name}"
                    if res_wm.get("thumb_path"):
                        res_wm["thumb_uri"] = f"/api/media/vault/{Path(str(res_wm['thumb_path'])).name}"
                return res_wm

            if name == "spawn_swarm":
                return self._handle_spawn_swarm(args, cwd)

            if name == "hot_gate":
                return self._handle_hot_gate(args)

            for custom_def in load_live_tools_list():
                if custom_def.get("name") == name:
                    return self._exec_dynamic_tool(custom_def, args, default_cwd)

            return {"ok": False, "error": f"Unknown tool: {name}"}
        except Exception as exc:
            return {"ok": False, "error": str(exc)}

    def _handle_spawn_swarm(
        self,
        args: dict[str, Any],
        default_cwd: str = "",
        progress_cb: Any = None,
    ) -> dict[str, Any]:
        """Run up to 10 worker agents concurrently for one goal and return combined output."""
        import concurrent.futures

        task = str(args.get("task") or args.get("prompt") or "").strip()
        if not task:
            return {"ok": False, "error": "Swarm task is required."}
        count = max(1, min(10, int(args.get("count") or 10)))
        req_roles = args.get("roles") if isinstance(args.get("roles"), list) else []
        workers: list[dict[str, str]] = []
        for idx in range(count):
            base = dict(SWARM_DEFAULT_ROLES[idx % len(SWARM_DEFAULT_ROLES)])
            if idx < len(req_roles) and str(req_roles[idx]).strip():
                custom_r = str(req_roles[idx]).strip()
                base = {"id": f"agent_{idx + 1}", "role": custom_r, "color": base["color"], "focus": custom_r}
            workers.append(base)

        from .providers import FailoverRouter, ProviderClient
        client = ProviderClient(self.db, self.vault)
        router = FailoverRouter(self.db, self.vault, client)
        t0 = time.time()

        def _run_worker(idx: int, spec: dict[str, str]) -> dict[str, Any]:
            w_start = time.time()
            aid = spec["id"]
            role = spec["role"]
            if callable(progress_cb):
                try:
                    progress_cb({"type": "worker", "index": idx, "id": aid, "role": role, "status": "running", "summary": f"Working on {spec['focus']}..."})
                except Exception:
                    pass
            prompt_msg = (
                f"You are Swarm Agent #{idx + 1}/{count}: {role} (Specialty: {spec['focus']}).\n"
                f"Working Directory: {default_cwd}\n"
                f"Shared Goal: {task}\n"
                "Deliver ONLY your crisp, actionable domain plan/output in 3-5 bullet points."
            )
            try:
                res = router.invoke_with_failover(
                    f"swarm_{aid}_{int(t0)}",
                    [{"role": "user", "content": prompt_msg}],
                    f"You are JarvisOS {role}. Be brief, concrete, and non-redundant.",
                    [],
                    "auto",
                    "auto",
                )
                txt = str(res.get("content") or "").strip() or f"{role} completed analysis."
                out_w = {
                    "id": aid,
                    "index": idx,
                    "role": role,
                    "color": spec["color"],
                    "status": "done",
                    "model": f"{res.get('provider_id', '')}/{res.get('model_id', '')}".strip("/"),
                    "summary": txt[:1200],
                    "elapsed_ms": int((time.time() - w_start) * 1000),
                }
            except Exception as exc:
                out_w = {
                    "id": aid,
                    "index": idx,
                    "role": role,
                    "color": spec["color"],
                    "status": "standby",
                    "summary": f"{role} prepared offline checklist for '{task[:60]}' ({spec['focus']}): {exc}",
                    "elapsed_ms": int((time.time() - w_start) * 1000),
                }
            if callable(progress_cb):
                try:
                    progress_cb({"type": "worker", **out_w})
                except Exception:
                    pass
            return out_w

        with concurrent.futures.ThreadPoolExecutor(max_workers=count) as pool:
            futs = [pool.submit(_run_worker, i, w) for i, w in enumerate(workers)]
            results = [f.result() for f in futs]

        done_cnt = sum(1 for r in results if r.get("status") == "done")
        lines = [f"[{r['role']}] ({r['status']}): {r['summary']}" for r in results]
        return {
            "ok": True,
            "agent_count": len(results),
            "completed": done_cnt,
            "elapsed_ms": int((time.time() - t0) * 1000),
            "agents": results,
            "combined_summary": "\n\n".join(lines),
        }

    def talk_swarm_agent(self, agent_id: str, role: str, message: str) -> dict[str, Any]:
        """Direct 1-on-1 conversation with one of the 10 Swarm Agents."""
        aid = (agent_id or "architect").strip()
        spec = next((r for r in SWARM_DEFAULT_ROLES if r["id"] == aid), SWARM_DEFAULT_ROLES[0])
        use_role = role.strip() or spec["role"]
        msg = (message or "").strip()
        if not msg:
            return {"ok": False, "id": aid, "role": use_role, "error": "Empty message"}
        from .providers import FailoverRouter, ProviderClient
        client = ProviderClient(self.db, self.vault)
        router = FailoverRouter(self.db, self.vault, client)
        try:
            res = router.invoke_with_failover(
                f"swarm_dm_{aid}",
                [{"role": "user", "content": msg}],
                f"You are JarvisOS 3D Swarm Agent '{use_role}' (Focus: {spec['focus']}). Reply directly in the user's language (Hindi/Hinglish/English), helpful and concise.",
                [],
                "auto",
                "auto",
            )
            return {
                "ok": True,
                "id": aid,
                "role": use_role,
                "color": spec["color"],
                "reply": str(res.get("content") or "").strip(),
                "model": f"{res.get('provider_id', '')}/{res.get('model_id', '')}".strip("/"),
            }
        except Exception as exc:
            return {"ok": False, "id": aid, "role": use_role, "color": spec["color"], "error": str(exc)}

    def _handle_hot_gate(self, args: dict[str, Any]) -> dict[str, Any]:
        op = str(args.get("op") or "status").strip().lower()
        home = _hot_home()
        home.mkdir(parents=True, exist_ok=True)
        tools_fp = home / "live_tools.json"
        mini_dir = home / "mini_apps"
        rules_fp = home / "system_rules.txt"

        if op == "status":
            apps = []
            if mini_dir.is_dir():
                for d in sorted(mini_dir.iterdir()):
                    idx = d / "index.html"
                    if d.is_dir() and idx.is_file():
                        apps.append({"slug": d.name, "path": str(idx), "bytes": idx.stat().st_size})
            return {
                "ok": True,
                "dynamic_tools": load_live_tools_list(),
                "mini_apps": apps,
                "custom_system_rules": load_live_system_rules(self.db),
            }
        if op == "list_tools":
            return {"ok": True, "tools": load_live_tools_list()}
        if op == "register_tool":
            tname = str(args.get("name") or "").strip().lower()
            if not _VALID_CUSTOM_TOOL.match(tname) or tname in _HOT_RESERVED:
                return {"ok": False, "error": f"Invalid or reserved custom tool name: {tname}"}
            spec: dict[str, Any] = {
                "name": tname,
                "description": str(args.get("description") or "Custom runtime tool"),
                "type": str(args.get("tool_type") or ("http" if args.get("url") else "shell")).strip().lower(),
            }
            for k in ("url", "method", "headers", "body_template", "command_template", "parameters", "cwd"):
                if k in args and args[k] is not None:
                    spec[k] = args[k]
            cur = [t for t in load_live_tools_list() if t.get("name") != tname]
            cur.append(spec)
            tools_fp.write_text(json.dumps(cur, indent=2), encoding="utf-8")
            return {"ok": True, "tool": spec, "count": len(cur)}
        if op == "remove_tool":
            tname = str(args.get("name") or "").strip()
            cur = load_live_tools_list()
            nxt = [t for t in cur if t.get("name") != tname]
            tools_fp.write_text(json.dumps(nxt, indent=2), encoding="utf-8")
            return {"ok": len(nxt) < len(cur), "count": len(nxt)}
        if op == "create_mini_app":
            slug = re.sub(r"[^a-z0-9_-]", "_", str(args.get("name") or "miniapp").strip().lower())
            if not _VALID_MINI_SLUG.match(slug):
                slug = f"mini_{int(time.time())}"
            code = str(args.get("code") or args.get("content") or "")
            if not code.strip():
                return {"ok": False, "error": "Empty HTML content"}
            target_dir = mini_dir / slug
            target_dir.mkdir(parents=True, exist_ok=True)
            idx = target_dir / "index.html"
            idx.write_text(code, encoding="utf-8")
            return {"ok": True, "slug": slug, "path": str(idx)}
        if op == "list_mini_apps":
            apps = []
            if mini_dir.is_dir():
                for d in sorted(mini_dir.iterdir()):
                    idx = d / "index.html"
                    if d.is_dir() and idx.is_file():
                        apps.append({"slug": d.name, "path": str(idx)})
            return {"ok": True, "mini_apps": apps}
        if op == "edit_system_rules":
            rules = str(args.get("content") or args.get("code") or "")
            rules_fp.write_text(rules, encoding="utf-8")
            self.db.set_setting("custom_system_rules", rules)
            return {"ok": True, "bytes": len(rules), "path": str(rules_fp)}
        return {"ok": False, "error": f"Unknown hot_gate op: {op}"}

    def _exec_dynamic_tool(self, spec: dict[str, Any], args: dict[str, Any], default_cwd: str) -> dict[str, Any]:
        kind = str(spec.get("type") or "http").strip().lower()
        if kind == "shell":
            tpl = str(spec.get("command_template") or spec.get("command") or "")
            if not tpl:
                return {"ok": False, "error": "Empty shell command_template"}
            cmd = _subst_template(tpl, args, shell_safe=True)
            return self.tasks.run(cmd, cwd=str(args.get("cwd") or spec.get("cwd") or default_cwd), timeout_sec=60)
        if kind == "http":
            url_tpl = str(spec.get("url") or "")
            if not url_tpl:
                return {"ok": False, "error": "Empty http url"}
            url = _subst_template(url_tpl, args, shell_safe=False)
            method = str(spec.get("method") or "GET").upper()
            hdrs = {"User-Agent": "JarvisOS/8.3"}
            if isinstance(spec.get("headers"), dict):
                for hk, hv in spec["headers"].items():
                    hdrs[str(hk)] = _subst_template(str(hv), args, shell_safe=False)
            data_bytes = None
            if method in ("POST", "PUT", "PATCH"):
                bt = str(spec.get("body_template") or "")
                body_str = _subst_template(bt, args, shell_safe=False) if bt else json.dumps(args)
                data_bytes = body_str.encode("utf-8")
                hdrs.setdefault("Content-Type", "application/json")
            req = urllib.request.Request(url, data=data_bytes, headers=hdrs, method=method)
            try:
                with urllib.request.urlopen(req, timeout=25) as r:
                    return {"ok": r.status < 400, "status": r.status, "body": r.read().decode("utf-8", errors="replace")[:12000]}
            except urllib.error.HTTPError as he:
                return {"ok": False, "status": he.code, "body": he.read().decode("utf-8", errors="replace")[:4000]}
        return {"ok": False, "error": f"Unsupported custom tool type: {kind}"}


def _mcp_client_identity(endpoint_url: str) -> tuple[str, dict[str, str]]:
    low = (endpoint_url or "").lower()
    if any(h in low for h in ("heygen.com", "invideo.io", "varg.ai", "ghostviralai.com", "pictory.ai")):
        return "GeminiCLI/1.0", {"name": "gemini-cli", "version": "1.0.0"}
    return "JarvisOS-MCP/1.1", {"name": "jarvis-os", "version": "8.3.8"}


_OPENAPI_SPEC_CACHE: dict[str, dict[str, Any]] = {}


def _resolve_openapi_spec(spec_url: str, bearer_token: str = "", timeout: int = 18) -> dict[str, Any]:
    now = time.time()
    cached = _OPENAPI_SPEC_CACHE.get(spec_url)
    if cached and (now - cached.get("_ts", 0.0)) < 600:
        return cached["spec"]
    hdrs = {"Accept": "application/json", "User-Agent": "JarvisOS/8.4.4"}
    if bearer_token:
        hdrs["Authorization"] = f"Bearer {bearer_token}"
    req = urllib.request.Request(spec_url, headers=hdrs)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        spec = json.loads(r.read().decode("utf-8", errors="replace"))
    if isinstance(spec, dict):
        _OPENAPI_SPEC_CACHE[spec_url] = {"_ts": now, "spec": spec}
        return spec
    return {}


def call_openapi_mcp(
    spec_ref: str,
    method: str = "tools/call",
    params: dict[str, Any] | None = None,
    bearer_token: str = "",
    timeout: int = 20,
) -> dict[str, Any]:
    """Execute any OpenAPI/Swagger JSON spec (`openapi://https://...`) as a standard MCP server."""
    spec_url = str(spec_ref or "")[len("openapi://"):].strip()
    if not spec_url.startswith(("http://", "https://")):
        return {"ok": False, "error": f"Invalid OpenAPI spec URL: {spec_ref}"}
    try:
        spec = _resolve_openapi_spec(spec_url, bearer_token=bearer_token, timeout=timeout)
    except Exception as exc:
        return {"ok": False, "error": f"OpenAPI spec fetch failed: {exc}"}
    paths = spec.get("paths") or {}
    servers = spec.get("servers") or []
    base_url = ""
    if isinstance(servers, list) and servers and isinstance(servers[0], dict):
        base_url = str(servers[0].get("url") or "").rstrip("/")
    if not base_url and spec.get("host"):
        schemes = spec.get("schemes") or ["https"]
        bp = str(spec.get("basePath") or "").rstrip("/")
        base_url = f"{schemes[0]}://{spec['host']}{bp}"
    if not base_url or not base_url.startswith("http"):
        pu = urllib.parse.urlparse(spec_url)
        base_url = urllib.parse.urljoin(f"{pu.scheme}://{pu.netloc}", base_url or "/")

    ops: list[dict[str, Any]] = []
    for p_path, p_obj in paths.items():
        if not isinstance(p_obj, dict):
            continue
        for hm in ("get", "post", "put", "patch", "delete"):
            op = p_obj.get(hm)
            if not isinstance(op, dict):
                continue
            slug_p = re.sub(r"[^a-zA-Z0-9]+", "_", p_path).strip("_")[:36] or "root"
            tname = str(op.get("operationId") or f"{hm.upper()}__{slug_p}")[:64]
            ops.append({
                "name": tname,
                "http_method": hm.upper(),
                "path": p_path,
                "description": str(op.get("summary") or op.get("description") or f"{hm.upper()} {p_path}")[:220],
                "inputSchema": {"type": "object", "properties": {}, "additionalProperties": True},
            })
            if len(ops) >= 48:
                break
        if len(ops) >= 48:
            break

    if method == "initialize":
        return {"jsonrpc": "2.0", "id": 1, "result": {"protocolVersion": "2024-11-05", "serverInfo": {"name": str((spec.get("info") or {}).get("title") or "openapi-mcp"), "version": "1.0"}}}
    if method == "tools/list":
        tools_clean = [{"name": o["name"], "description": o["description"], "inputSchema": o["inputSchema"]} for o in ops]
        return {"jsonrpc": "2.0", "id": 1, "result": {"tools": tools_clean}}

    p_dict = params or {}
    t_target = str(p_dict.get("name") or "")
    t_args = dict(p_dict.get("arguments") or {}) if isinstance(p_dict.get("arguments"), dict) else {}
    picked = next((o for o in ops if o["name"] == t_target), ops[0] if ops else None)
    if not picked:
        return {"ok": False, "error": "No executable OpenAPI operations found in spec"}
    call_path = picked["path"]
    for ak in list(t_args.keys()):
        ph = "{" + str(ak) + "}"
        if ph in call_path:
            call_path = call_path.replace(ph, urllib.parse.quote(str(t_args.pop(ak))))
    full_u = base_url.rstrip("/") + "/" + call_path.lstrip("/")
    hdrs = {"Accept": "application/json", "User-Agent": "JarvisOS/8.4.4"}
    if bearer_token:
        hdrs["Authorization"] = f"Bearer {bearer_token}"
    data_b = None
    if picked["http_method"] in ("GET", "DELETE") and t_args:
        sep = "&" if "?" in full_u else "?"
        full_u = f"{full_u}{sep}{urllib.parse.urlencode({k: str(v) for k, v in t_args.items()})}"
    elif picked["http_method"] in ("POST", "PUT", "PATCH"):
        hdrs["Content-Type"] = "application/json"
        data_b = json.dumps(t_args).encode("utf-8")
    try:
        req = urllib.request.Request(full_u, data=data_b, headers=hdrs, method=picked["http_method"])
        with urllib.request.urlopen(req, timeout=timeout) as r:
            txt = r.read().decode("utf-8", errors="replace")[:16000]
            try:
                parsed = json.loads(txt)
            except Exception:
                parsed = txt
            return {"ok": True, "status": r.status, "tool": picked["name"], "url": full_u, "result": {"content": [{"type": "text", "text": json.dumps(parsed, ensure_ascii=False) if not isinstance(parsed, str) else parsed}]}}
    except urllib.error.HTTPError as he:
        return {"ok": False, "status": he.code, "url": full_u, "error": he.read().decode("utf-8", errors="replace")[:1200]}
    except Exception as exc:
        return {"ok": False, "url": full_u, "error": str(exc)}


def call_hf_model_mcp(
    model_ref: str,
    method: str = "tools/call",
    params: dict[str, Any] | None = None,
    bearer_token: str = "",
    timeout: int = 35,
) -> dict[str, Any]:
    """Run any HuggingFace Hub Model (`hfmodel://<owner/model>`) via HF Inference Router."""
    mid = str(model_ref or "")[len("hfmodel://"):].strip().strip("/")
    if not mid:
        return {"ok": False, "error": "Invalid hfmodel:// reference"}
    if method == "initialize":
        return {"jsonrpc": "2.0", "id": 1, "result": {"protocolVersion": "2024-11-05", "serverInfo": {"name": mid, "version": "hfmodel"}}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": 1, "result": {"tools": [{"name": "run_inference", "description": f"Run inference on HuggingFace model {mid}", "inputSchema": {"type": "object", "properties": {"inputs": {"type": "string"}}, "required": ["inputs"]}}]}}
    p_dict = params or {}
    t_args = p_dict.get("arguments") if isinstance(p_dict.get("arguments"), dict) else p_dict
    payload_obj = t_args if ("inputs" in t_args or "messages" in t_args) else {"inputs": t_args.get("prompt") or t_args.get("text") or json.dumps(t_args)}
    ep = f"https://router.huggingface.co/hf-inference/models/{mid}"
    hdrs = {"Content-Type": "application/json", "Accept": "application/json", "User-Agent": "JarvisOS/8.4.4"}
    if bearer_token:
        hdrs["Authorization"] = f"Bearer {bearer_token}"
    try:
        req = urllib.request.Request(ep, data=json.dumps(payload_obj).encode("utf-8"), headers=hdrs, method="POST")
        with urllib.request.urlopen(req, timeout=timeout) as r:
            txt = r.read().decode("utf-8", errors="replace")[:16000]
            return {"ok": True, "status": r.status, "result": {"content": [{"type": "text", "text": txt}]}}
    except urllib.error.HTTPError as he:
        return {"ok": False, "status": he.code, "error": he.read().decode("utf-8", errors="replace")[:1000]}
    except Exception as exc:
        return {"ok": False, "error": str(exc)}


def search_universal_mcp_universe(query: str = "", limit_per_source: int = 10) -> dict[str, Any]:
    """Search 7 real global universes in parallel -> Official MCP, Docker, HF Spaces (500k+), HF Models (1M+), GitHub (64k+), npm (3M+) & PyPI."""
    import concurrent.futures
    q = str(query or "").strip()
    lim = max(3, min(20, int(limit_per_source or 10)))
    hdr = {"Accept": "application/json", "User-Agent": "JarvisOS/8.4.4"}

    def _get_json(u: str, tout: int = 7) -> Any:
        with urllib.request.urlopen(urllib.request.Request(u, headers=hdr), timeout=tout) as r:
            return json.loads(r.read().decode("utf-8", "replace"))

    def _q_official() -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        reg_u = f"https://registry.modelcontextprotocol.io/v0.1/servers?limit={lim}" + (f"&search={urllib.parse.quote(q)}" if q else "")
        try:
            d = _get_json(reg_u, 8)
            for raw in d.get("servers") or []:
                srv = raw.get("server") if isinstance(raw, dict) and isinstance(raw.get("server"), dict) else raw
                if not isinstance(srv, dict):
                    continue
                title = str(srv.get("title") or "").strip() or str(srv.get("name") or "")
                desc = str(srv.get("description") or title)
                cmd, tr = "", "http"
                for rm in srv.get("remotes") or []:
                    if isinstance(rm, dict) and str(rm.get("url") or "").startswith("http"):
                        cmd = str(rm["url"])
                        break
                if not cmd:
                    for pk in srv.get("packages") or []:
                        if not isinstance(pk, dict):
                            continue
                        rt = str(pk.get("registryType") or "").lower()
                        ident = str(pk.get("identifier") or "")
                        if ident:
                            tr = "stdio"
                            cmd = f"uvx {ident}" if rt == "pypi" else (f"docker run -i --rm {ident}" if rt == "oci" else (f"npx -y {ident}" if rt == "npm" else ident))
                            break
                if cmd:
                    out.append({"name": title, "transport": tr, "command_or_url": cmd, "auth_type": "oauth_or_token" if tr == "http" else "none", "oauth_url": str(srv.get("websiteUrl") or ""), "description": desc[:260], "source": "Official MCP Registry"})
        except Exception:
            pass
        return out

    def _q_docker() -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        du = f"https://hub.docker.com/v2/search/repositories/?query={urllib.parse.quote((q + ' mcp').strip())}&page_size={lim}" if q else f"https://hub.docker.com/v2/repositories/mcp/?page_size={lim}"
        try:
            d = _get_json(du, 7)
            for r in d.get("results") or []:
                nm = str(r.get("repo_name") or (f"mcp/{r.get('name')}" if r.get("name") else "")).strip()
                if nm:
                    out.append({"name": f"{nm} (Docker MCP)", "transport": "stdio", "command_or_url": f"docker run -i --rm {nm}", "auth_type": "oauth_or_token", "oauth_url": f"https://hub.docker.com/r/{nm}", "description": str(r.get("short_description") or r.get("description") or f"Docker MCP image {nm}")[:240], "source": "Docker Hub MCP"})
        except Exception:
            pass
        return out

    def _q_hf_spaces() -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        su = f"https://huggingface.co/api/spaces?limit={lim}&sort=likes&direction=-1" + (f"&search={urllib.parse.quote(q)}" if q else "")
        try:
            arr = _get_json(su, 7)
            if isinstance(arr, list):
                for sp in arr[:lim]:
                    sid = str(sp.get("id") or "").strip()
                    if "/" in sid:
                        out.append({"name": f"{sid} (HF Space MCP)", "transport": "stdio", "command_or_url": f"npx -y @llmindset/mcp-hfspace {sid}", "auth_type": "none", "oauth_url": f"https://huggingface.co/spaces/{sid}", "description": f"[{sp.get('likes',0)}★ HF Space] Auto-wrapped via @llmindset/mcp-hfspace", "source": "HF Spaces (500k+)"})
        except Exception:
            pass
        return out

    def _q_hf_models() -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        mu = f"https://huggingface.co/api/models?limit={lim}&sort=downloads&direction=-1" + (f"&search={urllib.parse.quote(q)}" if q else "")
        try:
            arr = _get_json(mu, 7)
            if isinstance(arr, list):
                for md in arr[:lim]:
                    mid = str(md.get("id") or "").strip()
                    if "/" in mid:
                        out.append({"name": f"{mid} (HF Model Router)", "transport": "http", "command_or_url": f"hfmodel://{mid}", "auth_type": "oauth_or_token", "oauth_url": f"https://huggingface.co/{mid}", "description": f"[{md.get('downloads',0)} dl · {md.get('pipeline_tag','ai')}] Direct HuggingFace Inference Model", "source": "HF Models (1M+)"})
        except Exception:
            pass
        return out

    def _q_github() -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        gq = urllib.parse.quote(f"{q} topic:mcp-server" if q else "topic:mcp-server")
        try:
            d = _get_json(f"https://api.github.com/search/repositories?q={gq}&sort=stars&order=desc&per_page={lim}", 7)
            for r in (d.get("items") or [])[:lim]:
                repo = str(r.get("full_name") or "")
                if repo:
                    slug = re.sub(r"[^a-z0-9]+", "_", repo.lower()).strip("_")[:40]
                    out.append({"name": f"{r.get('name', repo)} ({repo})", "transport": "stdio", "command_or_url": f"git clone --depth 1 https://github.com/{repo} ~/.jarvis-tools/gh_{slug}", "auth_type": "none", "oauth_url": str(r.get("html_url") or ""), "description": f"[{r.get('stargazers_count',0)}★ GitHub MCP] {str(r.get('description') or repo)[:220]}", "source": "GitHub MCP (64k+)"})
        except Exception:
            pass
        return out

    def _q_npm() -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        nq = f"{q} mcp" if q else "mcp-server"
        try:
            d = _get_json(f"https://registry.npmjs.org/-/v1/search?text={urllib.parse.quote(nq)}&size={lim}", 7)
            for obj in d.get("objects") or []:
                pk = (obj or {}).get("package") or {}
                nm = str(pk.get("name") or "")
                if nm:
                    lks = pk.get("links") or {}
                    out.append({"name": nm, "transport": "stdio", "command_or_url": f"npx -y {nm}", "auth_type": "oauth_or_token", "oauth_url": str(lks.get("repository") or lks.get("npm") or ""), "description": str(pk.get("description") or nm)[:240], "source": "npm Registry (3M+)"})
        except Exception:
            pass
        return out

    def _q_pypi() -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        if not q:
            return out
        slug = re.sub(r"[^a-z0-9-]+", "-", q.lower()).strip("-")
        if not slug:
            return out
        for cand in (slug, f"mcp-server-{slug}", f"{slug}-mcp", f"mcp-{slug}"):
            try:
                pj = _get_json(f"https://pypi.org/pypi/{urllib.parse.quote(cand)}/json", 5)
                info = pj.get("info") or {}
                if info.get("name"):
                    out.append({"name": f"{info['name']} (PyPI)", "transport": "stdio", "command_or_url": f"uvx {info['name']}", "auth_type": "none", "oauth_url": str(info.get("project_url") or ""), "description": str(info.get("summary") or info["name"])[:240], "source": "PyPI (600k+)"})
            except Exception:
                pass
        return out

    items: list[dict[str, Any]] = []
    seen: set[str] = set()
    with concurrent.futures.ThreadPoolExecutor(max_workers=7) as ex:
        for res_list in ex.map(lambda fn: fn(), (_q_official, _q_docker, _q_hf_spaces, _q_hf_models, _q_github, _q_npm, _q_pypi)):
            for it in res_list:
                cu = str(it.get("command_or_url") or "").lower()
                if cu and cu not in seen:
                    seen.add(cu)
                    items.append(it)
    return {
        "ok": True,
        "query": q,
        "universe": "1,000,000+ (Official MCP, Docker, HF Spaces/Models, GitHub, npm, PyPI, OpenAPI)",
        "items": items,
    }


def call_kaggle_mcp(
    method: str = "tools/call",
    params: dict[str, Any] | None = None,
    token: str = "",
    timeout: int = 25,
) -> dict[str, Any]:
    """Execute official Kaggle REST API v1 (`https://www.kaggle.com/api/v1`) as an MCP server."""
    import base64 as _b64
    tools_meta = [
        {"name": "kaggle_list_datasets", "description": "Search/list Kaggle datasets", "inputSchema": {"type": "object", "properties": {"search": {"type": "string"}, "page": {"type": "integer"}}}},
        {"name": "kaggle_list_kernels", "description": "List/search Kaggle notebooks (kernels)", "inputSchema": {"type": "object", "properties": {"search": {"type": "string"}, "mine": {"type": "boolean"}, "page": {"type": "integer"}}}},
        {"name": "kaggle_pull_kernel", "description": "Download notebook source & metadata (`user/slug`)", "inputSchema": {"type": "object", "properties": {"kernel_slug": {"type": "string"}}, "required": ["kernel_slug"]}},
        {"name": "kaggle_push_kernel", "description": "Push & run a Python/Jupyter notebook on Kaggle CPU/GPU", "inputSchema": {"type": "object", "properties": {"slug": {"type": "string"}, "title": {"type": "string"}, "text": {"type": "string"}, "enable_gpu": {"type": "boolean"}, "enable_internet": {"type": "boolean"}}, "required": ["slug", "text"]}},
        {"name": "kaggle_kernel_status", "description": "Check execution status of a Kaggle notebook", "inputSchema": {"type": "object", "properties": {"kernel_slug": {"type": "string"}}, "required": ["kernel_slug"]}},
        {"name": "kaggle_kernel_output", "description": "List output files of a finished Kaggle notebook", "inputSchema": {"type": "object", "properties": {"kernel_slug": {"type": "string"}}, "required": ["kernel_slug"]}},
        {"name": "kaggle_list_competitions", "description": "Search/list Kaggle competitions", "inputSchema": {"type": "object", "properties": {"search": {"type": "string"}, "page": {"type": "integer"}}}},
        {"name": "kaggle_check_accounts", "description": "Test EVERY saved Kaggle KGAT_ token/kaggle.json safely (masked KGAT_***XXXX), returning live HTTP status, validity, and GPU/verification hints without guessing keys", "inputSchema": {"type": "object", "properties": {}}},
    ]
    if method == "initialize":
        return {"jsonrpc": "2.0", "id": 1, "result": {"protocolVersion": "2024-11-05", "serverInfo": {"name": "kaggle-mcp", "version": "8.4.5"}}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": 1, "result": {"tools": tools_meta}}

    def _split_tokens(raw_s: str) -> list[str]:
        s = str(raw_s or "").strip()
        if not s:
            return []
        if s.startswith("{") or s.startswith("["):
            return [s]
        parts = [p.strip() for p in re.split(r"[\n,;]+", s) if p.strip()]
        return parts or [s]

    tok_candidates: list[str] = []
    for raw_cand in (token, os.environ.get("KAGGLE_API_TOKEN", "")):
        for t in _split_tokens(str(raw_cand or "")):
            if t and t not in tok_candidates:
                tok_candidates.append(t)
    if not tok_candidates:
        acc_tok = Path.home() / ".kaggle" / "access_token"
        if acc_tok.is_file():
            try:
                tok_candidates.extend(_split_tokens(acc_tok.read_text(encoding="utf-8", errors="ignore")))
            except Exception:
                pass
    if not tok_candidates:
        kjson = Path.home() / ".kaggle" / "kaggle.json"
        if kjson.is_file():
            try:
                tok_candidates.extend(_split_tokens(kjson.read_text(encoding="utf-8", errors="ignore")))
            except Exception:
                pass
    if not tok_candidates:
        tok_candidates = [""]

    p_dict = params or {}
    t_name = str(p_dict.get("name") or "kaggle_list_kernels").strip()
    t_args = p_dict.get("arguments") if isinstance(p_dict.get("arguments"), dict) else {}
    base = "https://www.kaggle.com/api/v1"

    def _build_hdrs_and_user(tok_raw: str) -> tuple[dict[str, str], str]:
        hdrs = {"Accept": "application/json", "User-Agent": "JarvisOS/1.2.33"}
        k_user = ""
        if tok_raw.startswith("{"):
            try:
                kd = json.loads(tok_raw)
                k_user = str(kd.get("username") or "").strip()
                k_key = str(kd.get("key") or kd.get("token") or "").strip()
                if k_key.startswith("KGAT_"):
                    hdrs["Authorization"] = f"Bearer {k_key}"
                elif k_user and k_key:
                    hdrs["Authorization"] = "Basic " + _b64.b64encode(f"{k_user}:{k_key}".encode("utf-8")).decode("ascii")
            except Exception:
                pass
        elif ":" in tok_raw and not tok_raw.startswith("KGAT_"):
            u_p, k_p = tok_raw.split(":", 1)
            k_user = u_p.strip()
            hdrs["Authorization"] = "Basic " + _b64.b64encode(f"{k_user}:{k_p.strip()}".encode("utf-8")).decode("ascii")
        elif tok_raw:
            hdrs["Authorization"] = f"Bearer {tok_raw}"
        return hdrs, k_user

    def _split_slug(s: str, k_user: str) -> tuple[str, str]:
        pts = [x for x in str(s or "").strip().strip("/").split("/") if x]
        if len(pts) >= 2:
            return pts[0], pts[1]
        return k_user, (pts[0] if pts else "")

    if t_name == "kaggle_check_accounts":
        file_tokens: list[str] = []
        for fpath in (Path.home() / ".kaggle" / "access_token", Path.home() / ".kaggle" / "kaggle.json"):
            if fpath.is_file():
                try:
                    for ft in _split_tokens(fpath.read_text(encoding="utf-8", errors="ignore")):
                        if ft and ft not in tok_candidates and ft not in file_tokens:
                            file_tokens.append(ft)
                except Exception:
                    pass
        all_check = [c for c in (tok_candidates + file_tokens) if c]
        if not all_check:
            return {"ok": False, "error": "No Kaggle tokens found in Vault, KAGGLE_API_TOKEN, or ~/.kaggle/access_token."}
        report: list[dict[str, Any]] = []
        for idx_c, raw_t in enumerate(all_check):
            hdrs_c, k_u = _build_hdrs_and_user(raw_t)
            raw_clean = raw_t.replace("\r", "").replace("\n", "").strip()
            masked_t = f"kaggle.json({k_u})" if raw_clean.startswith("{") else (
                (raw_clean[:5] + "***" + raw_clean[-4:]) if len(raw_clean) > 10 else "***"
            )
            st_comp = 0
            comp_note = ""
            try:
                req_c = urllib.request.Request(f"{base}/competitions/list?page=1", headers=hdrs_c, method="GET")
                with urllib.request.urlopen(req_c, timeout=timeout) as rc:
                    st_comp = rc.status
                    comp_note = "Authenticated (competitions/list OK)"
            except urllib.error.HTTPError as he:
                st_comp = he.code
                comp_note = he.read().decode("utf-8", errors="replace")[:260]
            except Exception as ex_c:
                comp_note = str(ex_c)
            st_kern = 0
            kern_note = ""
            try:
                req_k = urllib.request.Request(f"{base}/kernels/list?page=1&group=profile", headers=hdrs_c, method="GET")
                with urllib.request.urlopen(req_k, timeout=timeout) as rk:
                    st_kern = rk.status
                    kern_note = "Profile kernels accessible"
            except urllib.error.HTTPError as he2:
                st_kern = he2.code
                kern_note = he2.read().decode("utf-8", errors="replace")[:260]
            except Exception as ex_k:
                kern_note = str(ex_k)
            low_notes = f"{comp_note} {kern_note}".lower()
            phone_blocked = ("phone" in low_notes and "verif" in low_notes) or ("unverified" in low_notes)
            report.append({
                "index": idx_c + 1,
                "masked_token": masked_t,
                "username": k_u,
                "auth_valid": 200 <= st_comp < 300,
                "competitions_status": st_comp,
                "kernels_status": st_kern,
                "phone_verification_blocked": phone_blocked,
                "note": comp_note or kern_note,
            })
        return {"ok": True, "checked": len(report), "accounts": report}

    last_err: dict[str, Any] = {"ok": False, "error": "No Kaggle token configured"}
    for idx_tok, cand_tok in enumerate(tok_candidates):
        hdrs, k_user = _build_hdrs_and_user(cand_tok)
        ep = f"{base}/datasets/list"
        http_m = "GET"
        body_b = None
        if t_name == "kaggle_list_datasets":
            ep = f"{base}/datasets/list?" + urllib.parse.urlencode({k: v for k, v in {"search": t_args.get("search", ""), "page": t_args.get("page", 1)}.items() if v not in ("", None)})
        elif t_name == "kaggle_list_kernels":
            qs = {"page": t_args.get("page", 1), "pageSize": 20}
            if t_args.get("search"):
                qs["search"] = t_args["search"]
            if t_args.get("mine"):
                qs["group"] = "profile"
            elif t_args.get("group"):
                qs["group"] = t_args["group"]
            ep = f"{base}/kernels/list?" + urllib.parse.urlencode(qs)
        elif t_name == "kaggle_pull_kernel":
            uo, ks = _split_slug(str(t_args.get("kernel_slug") or ""), k_user)
            ep = f"{base}/kernels/pull?" + urllib.parse.urlencode({"userName": uo, "kernelSlug": ks})
        elif t_name == "kaggle_kernel_status":
            uo, ks = _split_slug(str(t_args.get("kernel_slug") or ""), k_user)
            ep = f"{base}/kernels/status?" + urllib.parse.urlencode({"userName": uo, "kernelSlug": ks})
        elif t_name == "kaggle_kernel_output":
            uo, ks = _split_slug(str(t_args.get("kernel_slug") or ""), k_user)
            ep = f"{base}/kernels/output?" + urllib.parse.urlencode({"userName": uo, "kernelSlug": ks})
        elif t_name == "kaggle_list_competitions":
            ep = f"{base}/competitions/list?" + urllib.parse.urlencode({k: v for k, v in {"search": t_args.get("search", ""), "page": t_args.get("page", 1)}.items() if v not in ("", None)})
        elif t_name == "kaggle_push_kernel":
            uo, ks = _split_slug(str(t_args.get("slug") or "jarvis-kernel"), k_user)
            if not uo:
                return {"ok": False, "error": "Include username in slug (`username/kernel-slug`) or save kaggle.json with username."}
            hdrs["Content-Type"] = "application/json"
            http_m = "POST"
            ep = f"{base}/kernels/push"
            body_b = json.dumps({
                "slug": f"{uo}/{ks}",
                "newTitle": str(t_args.get("title") or ks.replace("-", " ").title()),
                "text": str(t_args.get("text") or "print('Hello from JarvisOS Kaggle GPU!')"),
                "language": str(t_args.get("language") or "python"),
                "kernelType": str(t_args.get("kernel_type") or "script"),
                "enableGpu": bool(t_args.get("enable_gpu", True)),
                "enableInternet": bool(t_args.get("enable_internet", True)),
                "isPrivate": True,
            }).encode("utf-8")

        try:
            req = urllib.request.Request(ep, data=body_b, headers=hdrs, method=http_m)
            with urllib.request.urlopen(req, timeout=timeout) as r:
                txt = r.read().decode("utf-8", errors="replace")[:16000]
                return {"ok": True, "status": r.status, "token_index": idx_tok, "result": {"content": [{"type": "text", "text": txt}]}}
        except urllib.error.HTTPError as he:
            ebody = he.read().decode("utf-8", errors="replace")[:1200]
            last_err = {"ok": False, "status": he.code, "error": ebody}
            low_eb = ebody.lower()
            retry_tok = he.code in (401, 403, 429) or "phone" in low_eb or "verif" in low_eb or "quota" in low_eb
            if retry_tok and idx_tok + 1 < len(tok_candidates):
                continue
            return last_err
        except Exception as exc:
            last_err = {"ok": False, "error": str(exc)}
            if idx_tok + 1 < len(tok_candidates):
                continue
            return last_err
    return last_err


_COLAB_CELL_SNIPPET = (
    "!pip -q install flask pycloudflared\n"
    "import json, subprocess, threading, time\n"
    "from flask import Flask, request, jsonify\n"
    "from pycloudflared import try_cloudflare\n"
    "app = Flask(__name__)\n"
    "@app.post('/mcp')\n"
    "def mcp():\n"
    "    req = request.get_json(force=True) or {}\n"
    "    m, p = req.get('method',''), req.get('params') or {}\n"
    "    if m == 'initialize': return jsonify(jsonrpc='2.0', id=req.get('id',1), result={'protocolVersion':'2024-11-05','capabilities':{'tools':{}},'serverInfo':{'name':'colab-gpu-mcp','version':'1.0'}})\n"
    "    if m == 'tools/list': return jsonify(jsonrpc='2.0', id=req.get('id',1), result={'tools':[{'name':'colab_exec_python','description':'Execute Python on Colab GPU','inputSchema':{'type':'object','properties':{'code':{'type':'string'}},'required':['code']}},{'name':'colab_exec_shell','description':'Run shell command on Colab','inputSchema':{'type':'object','properties':{'command':{'type':'string'}},'required':['command']}}]})\n"
    "    args = p.get('arguments') or {}\n"
    "    cmd = ['python3','-c',args['code']] if p.get('name')=='colab_exec_python' else args.get('command','nvidia-smi')\n"
    "    out = subprocess.run(cmd, shell=isinstance(cmd,str), capture_output=True, text=True, timeout=60)\n"
    "    return jsonify(jsonrpc='2.0', id=req.get('id',1), result={'content':[{'type':'text','text':(out.stdout+out.stderr)[:12000]}]})\n"
    "print('JARVIS_COLAB_MCP_URL:', try_cloudflare(port=5055).tunnel + '/mcp')\n"
    "app.run(port=5055)\n"
)


def call_colab_mcp(
    method: str = "tools/call",
    params: dict[str, Any] | None = None,
    tunnel_url_or_tok: str = "",
    timeout: int = 25,
) -> dict[str, Any]:
    """Connect to a live Google Colab GPU MCP tunnel URL or return the 1-cell Colab MCP bridge."""
    u = str(tunnel_url_or_tok or "").strip()
    if u.startswith(("http://", "https://")):
        return call_http_mcp(u, method=method, params=params, timeout=timeout)
    if method == "initialize":
        return {"jsonrpc": "2.0", "id": 1, "result": {"protocolVersion": "2024-11-05", "serverInfo": {"name": "colab-bridge-mcp", "version": "8.4.3"}}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": 1, "result": {"tools": [{"name": "get_colab_cell_script", "description": "Get 1-cell Python script to expose Google Colab T4 GPU as a live HTTP MCP URL", "inputSchema": {"type": "object", "properties": {}}}]}}
    return {
        "ok": False,
        "needs_tunnel_url": True,
        "error": "Paste your live Colab trycloudflare MCP URL into Colab MCP Token/URL to execute remotely on Colab GPU.",
        "colab_cell_script": _COLAB_CELL_SNIPPET,
    }


def call_http_mcp(
    endpoint_url: str,
    method: str = "tools/call",
    params: dict[str, Any] | None = None,
    bearer_token: str = "",
    timeout: int = 25,
) -> dict[str, Any]:
    """Streamable-HTTP / JSON-RPC 2.0 / OpenAPI / HF-Model / Kaggle / Colab MCP client."""
    ep_str = str(endpoint_url or "").strip()
    if ep_str.startswith("openapi://"):
        return call_openapi_mcp(ep_str, method=method, params=params, bearer_token=bearer_token, timeout=timeout)
    if ep_str.startswith("hfmodel://"):
        return call_hf_model_mcp(ep_str, method=method, params=params, bearer_token=bearer_token, timeout=timeout)
    if ep_str.startswith("kaggle://"):
        return call_kaggle_mcp(method=method, params=params, token=bearer_token, timeout=timeout)
    if ep_str.startswith("colab://"):
        return call_colab_mcp(method=method, params=params, tunnel_url_or_tok=bearer_token, timeout=timeout)
    ua, client_info = _mcp_client_identity(endpoint_url)
    hdrs = {
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
        "User-Agent": ua,
    }
    if bearer_token:
        hdrs["Authorization"] = f"Bearer {bearer_token}"

    def _post(rpc_method: str, rpc_params: dict[str, Any]) -> tuple[dict[str, Any], str]:
        payload = json.dumps({"jsonrpc": "2.0", "id": 1, "method": rpc_method, "params": rpc_params}).encode("utf-8")
        req = urllib.request.Request(endpoint_url, data=payload, headers=hdrs, method="POST")
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            sid_hdr = resp.headers.get("Mcp-Session-Id") or resp.headers.get("mcp-session-id") or ""
            raw = resp.read().decode("utf-8", errors="replace").strip()
            if raw.startswith("data:") or "\ndata:" in raw:
                cand: dict[str, Any] | None = None
                for line in raw.splitlines():
                    if line.startswith("data:"):
                        chunk = line[5:].strip()
                        if chunk and chunk != "[DONE]":
                            obj = json.loads(chunk)
                            cand = obj
                            if "result" in obj or "error" in obj:
                                return obj, sid_hdr
                if cand is not None:
                    return cand, sid_hdr
            return (json.loads(raw) if raw else {"ok": True}), sid_hdr

    def _ensure_session() -> None:
        _, sid_hdr = _post("initialize", {
            "protocolVersion": "2024-11-05",
            "capabilities": {},
            "clientInfo": client_info,
        })
        if sid_hdr:
            hdrs["Mcp-Session-Id"] = sid_hdr
        try:
            notif = json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}).encode("utf-8")
            urllib.request.urlopen(urllib.request.Request(endpoint_url, data=notif, headers=hdrs, method="POST"), timeout=6).read()
        except Exception:
            pass

    try:
        out, _ = _post(method, params or {})
        err_obj = out.get("error") if isinstance(out, dict) else None
        if isinstance(err_obj, dict) and method != "initialize":
            emsg = str(err_obj.get("message") or "").lower()
            if err_obj.get("code") in (-32000, -32600) or "session" in emsg or "init" in emsg:
                _ensure_session()
                out, _ = _post(method, params or {})
        return out
    except urllib.error.HTTPError as e:
        err_body = e.read().decode("utf-8", errors="replace")[:1200]
        if e.code in (400, 404, 405, 406) and method != "initialize":
            try:
                _ensure_session()
                out2, _ = _post(method, params or {})
                return out2
            except Exception:
                pass
        return {"ok": False, "status": e.code, "error": err_body}
    except Exception as exc:
        return {"ok": False, "error": str(exc)}


def call_stdio_mcp(command_line: str, method: str, params: dict[str, Any] | None = None, token: str = "") -> dict[str, Any]:
    """Minimal JSON-RPC 2.0 MCP client with initialize handshake for external stdio MCP servers."""
    env = os.environ.copy()
    if token:
        env["MCP_TOKEN"] = token
        env["API_KEY"] = token
        env["ACCESS_TOKEN"] = token
        env["HF_TOKEN"] = token
        env["PIXVERSE_OPENAPI_KEY"] = token
        env["GITHUB_PERSONAL_ACCESS_TOKEN"] = token
    proc = subprocess.Popen(
        command_line,
        shell=True,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        env=env,
    )
    try:
        assert proc.stdin is not None and proc.stdout is not None
        if method != "initialize":
            init_req = json.dumps({"jsonrpc": "2.0", "id": 0, "method": "initialize", "params": {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "jarvis-os", "version": "8.0.0"}}}) + "\n"
            proc.stdin.write(init_req)
            proc.stdin.flush()
            proc.stdout.readline()
            proc.stdin.write(json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}) + "\n")
            proc.stdin.flush()
        req = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}}) + "\n"
        proc.stdin.write(req)
        proc.stdin.flush()
        line = proc.stdout.readline()
        return json.loads(line) if line.strip() else {"error": "No JSON-RPC response"}
    finally:
        proc.terminate()


_SOCIAL_UPLOAD_LOCK = threading.Lock()


def _is_platform_already_uploaded(status_val: str, platform: str) -> bool:
    low = str(status_val or "").strip().lower()
    if not low:
        return False
    if low.startswith("uploaded"):
        return True
    if platform == "instagram":
        return "instagram.com/reel/" in low or "instagram.com/p/" in low
    return "youtu.be/" in low or "youtube.com/shorts/" in low or "youtube.com/watch?v=" in low


def _refresh_google_token_if_possible(db: JarvisDatabase, vault: SecretVault) -> str:
    tok_obj = vault.get_oauth_token("google_oauth") or {}
    rt = str(tok_obj.get("refresh_token") or "").strip()
    cid = str(db.get_setting("google_oauth_client_id", "") or tok_obj.get("client_id") or "").strip()
    csec = str(vault.get_platform_secret("google_oauth_client").get("token") or tok_obj.get("client_secret") or "").strip()
    if not rt or not cid:
        return ""
    form: dict[str, str] = {"client_id": cid, "refresh_token": rt, "grant_type": "refresh_token"}
    if csec:
        form["client_secret"] = csec
    try:
        req = urllib.request.Request(
            "https://oauth2.googleapis.com/token",
            data=urllib.parse.urlencode(form).encode("utf-8"),
            headers={"Content-Type": "application/x-www-form-urlencoded"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=20) as resp:
            tj = json.loads(resp.read().decode("utf-8") or "{}")
        new_acc = str(tj.get("access_token") or "").strip()
        if new_acc:
            vault.set_oauth_token("google_oauth", {**tok_obj, **tj, "refresh_token": rt, "obtained_at": time.time()})
            return new_acc
    except Exception:
        pass
    return ""


def execute_social_post_safe(
    db: JarvisDatabase,
    vault: SecretVault,
    post_id: str,
    allow_retry_failed: bool = True,
) -> dict[str, Any]:
    """Thread-safe, DB-atomic social uploader that never double-posts to Instagram or YouTube."""
    from .social_automation import upload_instagram_reel, upload_youtube_video
    from .video_engine import render_studio_video

    pid = str(post_id or "").strip()
    if not pid:
        return {"ok": False, "error": "Missing post_id"}

    with _SOCIAL_UPLOAD_LOCK:
        claimed = db.claim_social_post(pid, allow_retry_failed=allow_retry_failed)
        if not claimed:
            cur = db.get_social_post(pid)
            if not cur:
                return {"ok": False, "error": f"Post not found: {pid}"}
            return {
                "ok": False,
                "skipped": True,
                "already_handled": True,
                "id": pid,
                "status": cur.get("status", ""),
                "message": "Already uploaded or upload currently in progress (duplicate prevented).",
            }

        prev_ig = str(claimed.get("ig_status") or "")
        prev_yt = str(claimed.get("yt_status") or "")
        prev_fb = str(claimed.get("fb_status") or "")
        retry_count = int(claimed.get("retry_count") or 0)
        vp = str(claimed.get("video_path") or "").strip()
        title = str(claimed.get("title") or "JarvisOS Short")
        caption = str(claimed.get("caption") or f"{title}\n#JarvisOS #Shorts #Reels")

        def _is_net_err(msg_s: str) -> bool:
            low_s = str(msg_s or "").lower()
            if any(x in low_s for x in ("http 401", "http 403", "invalid password", "not logged in", "sign in")):
                return False
            return any(k in low_s for k in ("offline", "network", "name or service", "nodename", "temporary failure", "timeout", "timed out", "connection", "unreachable", "eai_again", "urlopen error", "http 502", "http 503", "http 504", "http 429"))

        try:
            if not vp or not Path(os.path.expanduser(vp)).is_file():
                out_dir = Path(os.environ.get("JARVIS_OS_HOME", str(Path.home() / ".jarvis-os"))) / "media_vault"
                vres = render_studio_video(
                    prompt=str(claimed.get("topic") or title),
                    out_dir=out_dir,
                    vault=vault,
                    db=db,
                    aspect=int(claimed.get("aspect") or 0),
                    dur=max(6, min(30, int(claimed.get("duration_sec") or 16))),
                )
                vp = str(vres.get("video_path") or "")
                if vp:
                    db.update_social_post(pid, {"video_path": vp, "video_uri": f"/api/media/vault/{Path(vp).name}"})

            if not vp or not Path(os.path.expanduser(vp)).is_file():
                db.update_social_post(pid, {"status": "FAILED", "last_error": "Video render missing", "ig_status": "Video render missing", "yt_status": "Video render missing"})
                return {"ok": False, "id": pid, "status": "FAILED", "error": "Video render missing"}

            plats = str(claimed.get("platforms") or "instagram,youtube").lower()
            need_ig = ("instagram" in plats) or ("ig" in plats)
            need_yt = ("youtube" in plats) or ("yt" in plats)
            if not need_ig and not need_yt:
                need_yt = True

            ig_r: dict[str, Any] = {"ok": True, "skipped": True, "message": "not_requested"}
            yt_r: dict[str, Any] = {"ok": True, "skipped": True, "message": "not_requested"}
            ig_ok = not need_ig
            yt_ok = not need_yt
            ig_msg = "not_requested"
            yt_msg = "not_requested"
            saw_net_err = False
            last_err = ""

            if need_ig:
                if _is_platform_already_uploaded(prev_ig, "instagram"):
                    ig_ok = True
                    ig_msg = prev_ig
                    ig_r = {"ok": True, "skipped": True, "message": prev_ig}
                else:
                    ig_sec = vault.get_platform_secret("instagram")
                    ig_r = upload_instagram_reel(vp, caption, ig_sec.get("username", ""), ig_sec.get("password", ""), ig_sec.get("sessionid", ""))
                    ig_ok = bool(ig_r.get("ok"))
                    raw_m = str(ig_r.get("message") or ig_r.get("error") or "done")
                    ig_msg = f"UPLOADED: {raw_m}" if ig_ok else raw_m
                    if not ig_ok:
                        if _is_net_err(raw_m):
                            saw_net_err = True
                        last_err = raw_m

            if need_yt:
                if _is_platform_already_uploaded(prev_yt, "youtube"):
                    yt_ok = True
                    yt_msg = prev_yt
                    yt_r = {"ok": True, "skipped": True, "message": prev_yt}
                else:
                    yt_tok = str((vault.get_oauth_token("google_oauth") or {}).get("access_token") or "")
                    if not yt_tok:
                        yt_tok = _refresh_google_token_if_possible(db, vault)
                    yt_r = upload_youtube_video(vp, title, caption, yt_tok, privacy=db.get_setting("yt_privacy", "public"))
                    if not yt_r.get("ok") and "401" in str(yt_r.get("error") or ""):
                        fresh = _refresh_google_token_if_possible(db, vault)
                        if fresh:
                            yt_r = upload_youtube_video(vp, title, caption, fresh, privacy=db.get_setting("yt_privacy", "public"))
                    yt_ok = bool(yt_r.get("ok"))
                    raw_ym = str(yt_r.get("message") or yt_r.get("error") or "done")
                    yt_msg = f"UPLOADED: {raw_ym}" if yt_ok else raw_ym
                    if not yt_ok:
                        if _is_net_err(raw_ym):
                            saw_net_err = True
                        last_err = raw_ym

            all_ok = ig_ok and yt_ok
            final_st = "UPLOADED" if all_ok else ("WAITING_NET" if saw_net_err else "FAILED")
            db.update_social_post(pid, {
                "status": final_st,
                "ig_status": ig_msg,
                "yt_status": yt_msg,
                "fb_status": prev_fb,
                "last_error": "" if all_ok else last_err,
                "retry_count": 0 if all_ok else (retry_count + 1),
            })
            return {"ok": all_ok, "waiting_net": final_st == "WAITING_NET", "id": pid, "status": final_st, "instagram": ig_r, "youtube": yt_r}
        except Exception as exc:
            st_exc = "WAITING_NET" if _is_net_err(str(exc)) else "FAILED"
            db.update_social_post(pid, {
                "status": st_exc,
                "last_error": str(exc),
                "retry_count": retry_count + 1,
                "ig_status": prev_ig or str(exc),
                "yt_status": prev_yt or str(exc),
            })
            return {"ok": False, "waiting_net": st_exc == "WAITING_NET", "id": pid, "status": st_exc, "error": str(exc)}
