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
    """Self-controlled built-in Browser Engine (DOM snapshot + form/click automation).

    Works autonomously even headless without needing a user to click step-by-step:
    keeps per-tab URL, HTML/text DOM index ([e1], [e2] links/buttons/inputs), cookies/session
    across turns, and upgrades to Chromium/Playwright if available on Linux desktop.
    """

    def __init__(self) -> None:
        self.url: str = "about:blank"
        self.title: str = "JarvisOS Browser"
        self.html: str = ""
        self.text: str = ""
        self.elements: list[dict[str, str]] = []
        self.form_values: dict[str, str] = {}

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
        if op == "open":
            if not url:
                return {"ok": False, "error": "url is required"}
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 JarvisOS/1.0"})
            with urllib.request.urlopen(req, timeout=25) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
                self.url = resp.geturl()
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
        "description": "Autonomous self-controlling browser: open URL, snapshot DOM elements, click, type, submit, scroll, back, or get_text.",
        "parameters": {
            "type": "object",
            "properties": {
                "op": {"type": "string", "enum": ["open", "snapshot", "click", "type", "submit", "scroll", "back", "get_text", "eval"]},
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
        "description": "Search & call ANY of 1,200+ MCP servers (use server_id='search' & method='search' & tool_name='query' to discover MCPs, or tools/list & tools/call across HTTP/OAuth/Stdio MCPs).",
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
        "name": "create_video",
        "description": "Create playable HD MP4 videos in chat or batch-schedule 1..100 videos daily onto Instagram & YouTube (optionally cloning style from reference URL).",
        "parameters": {
            "type": "object",
            "properties": {
                "prompt": {"type": "string"},
                "reference_url": {"type": "string"},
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
        "name": "social_campaign",
        "description": "Automate Instagram (via GitHub Instagram-CLI-python / instagrapi repo) and YouTube daily 100-video scheduling & uploads.",
        "parameters": {
            "type": "object",
            "properties": {
                "op": {"type": "string"},
                "ig_username": {"type": "string"},
                "ig_password": {"type": "string"},
                "ig_sessionid": {"type": "string"},
                "topic": {"type": "string"},
                "reference_url": {"type": "string"},
                "count": {"type": "integer"},
                "daily_time": {"type": "string"},
                "platforms": {"type": "string"},
                "post_id": {"type": "string"},
            },
            "required": ["op"],
        },
    },
]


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
                if (dest / ".git").is_dir():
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

            if name == "create_video":
                from .social_automation import build_batch_schedule_items
                import math, struct, tempfile, wave
                prompt = str(args.get("prompt") or "JarvisOS Creator Short").strip()
                ref_url = str(args.get("reference_url") or "").strip()
                count = max(1, min(100, int(args.get("count") or 1)))
                sched = bool(args.get("schedule_daily", False)) or count > 1
                dtime = str(args.get("schedule_time") or self.db.get_setting("social_schedule_time", "19:00"))
                plats = str(args.get("platforms") or self.db.get_setting("social_default_platforms", "instagram,youtube"))
                aspect = int(args.get("aspect") or 0)
                dur = max(6, min(30, int(args.get("duration_sec") or 16)))
                out_dir = Path(os.environ.get("JARVIS_OS_HOME", Path.home() / ".jarvis-os")) / "media_vault"
                out_dir.mkdir(parents=True, exist_ok=True)
                rendered_path = ""
                if shutil.which("ffmpeg"):
                    from .voice_tts import estimate_word_timings, synthesize_best_voice
                    fname = f"jarvis_vid_{int(time.time())}.mp4"
                    mp4_file = out_dir / fname
                    w, h = (720, 1280) if aspect == 0 else (1280, 720)
                    scene_count = 6
                    seg_dur = max(1.0, dur / float(scene_count))
                    with tempfile.TemporaryDirectory() as td:
                        tdp = Path(td)
                        # 1. Human Neural Voiceover (ElevenLabs Viraj/Bunty/Laksh or Zero-Key Edge Neural v2)
                        voice_mp3, words, _vprov = synthesize_best_voice(prompt, vault=self.vault, db=self.db)
                        voice_path = tdp / "voice.mp3"
                        has_voice = len(voice_mp3) > 512
                        if has_voice:
                            voice_path.write_bytes(voice_mp3)
                        if not words:
                            words = estimate_word_timings(prompt, dur)

                        # 2. Pollinations AI images cropped bottom 13% to strip watermark, else dark studio gradients
                        clip_paths = []
                        pw, ph = w // 2, h // 2
                        palettes = [
                            ((11, 16, 32), (30, 27, 75), (34, 211, 238)),
                            ((16, 20, 44), (49, 46, 129), (99, 102, 241)),
                            ((8, 28, 44), (15, 52, 96), (56, 189, 248)),
                            ((24, 14, 38), (88, 28, 135), (244, 114, 182)),
                            ((12, 28, 36), (17, 68, 72), (52, 211, 153)),
                            ((15, 23, 42), (30, 41, 59), (251, 146, 60)),
                        ]
                        for si in range(scene_count):
                            got_ai = False
                            raw_img = tdp / f"ai_{si}.jpg"
                            crop_img = tdp / f"s_{si}.jpg"
                            try:
                                q_enc = urllib.parse.quote(f"{prompt}, shot {si + 1}, dark editorial studio photography, zero text, zero watermark")
                                req_h = min(1440, int(h * 1.14))
                                iu = f"https://image.pollinations.ai/prompt/{q_enc}?width={w}&height={req_h}&model=flux&nologo=true&seed={1000 + si * 77}"
                                r_img = urllib.request.Request(iu, headers={"User-Agent": "Mozilla/5.0 JarvisOS/7.9.5"})
                                with urllib.request.urlopen(r_img, timeout=4) as resp:
                                    b = resp.read()
                                    if len(b) > 2048:
                                        raw_img.write_bytes(b)
                                        cp_res = subprocess.run(
                                            ["ffmpeg", "-y", "-i", str(raw_img), "-vf", f"crop=iw:ih*0.87:0:0,scale={w}:{h}:force_original_aspect_ratio=increase,crop={w}:{h}", "-q:v", "2", str(crop_img)],
                                            capture_output=True, timeout=15,
                                        )
                                        if cp_res.returncode == 0 and crop_img.is_file():
                                            clip_paths.append(crop_img)
                                            got_ai = True
                            except Exception:
                                pass
                            if not got_ai:
                                c_top, c_bot, c_acc = palettes[si % len(palettes)]
                                ppm_p = tdp / f"s_{si}.ppm"
                                rows_b = bytearray(f"P6\n{pw} {ph}\n255\n".encode("ascii"))
                                cy, cx = int(ph * (0.35 + 0.06 * si)), int(pw * (0.38 + 0.1 * (si % 3)))
                                for py in range(ph):
                                    t_y = py / float(max(1, ph - 1))
                                    r0 = int(c_top[0] * (1 - t_y) + c_bot[0] * t_y)
                                    g0 = int(c_top[1] * (1 - t_y) + c_bot[1] * t_y)
                                    b0 = int(c_top[2] * (1 - t_y) + c_bot[2] * t_y)
                                    for px in range(pw):
                                        dist = math.hypot(px - cx, py - cy)
                                        glow = max(0.0, 1.0 - dist / (pw * 0.62))
                                        rows_b.append(min(255, int(r0 + c_acc[0] * 0.36 * glow)))
                                        rows_b.append(min(255, int(g0 + c_acc[1] * 0.36 * glow)))
                                        rows_b.append(min(255, int(b0 + c_acc[2] * 0.36 * glow)))
                                ppm_p.write_bytes(bytes(rows_b))
                                clip_paths.append(ppm_p)

                        # 3. Studio warm pad + sub-bass BGM WAV
                        wav_p = tdp / "bgm.wav"
                        sr_rate = 22050
                        chords = [(220.0, 277.18, 329.63), (196.0, 246.94, 293.66), (174.61, 220.0, 261.63), (164.81, 207.65, 246.94)]
                        total_smp = int(dur * sr_rate)
                        pcm = bytearray()
                        for k in range(total_smp):
                            t = k / float(sr_rate)
                            ch = chords[int(t / max(0.8, seg_dur)) % len(chords)]
                            pad = sum(math.sin(2.0 * math.pi * f * t) + 0.25 * math.sin(4.0 * math.pi * f * t) for f in ch) / (len(ch) * 1.25)
                            sub = 0.4 * math.sin(2.0 * math.pi * (ch[0] * 0.5) * t)
                            env = (0.14 if has_voice else 0.28) * min(1.0, t * 2.5, max(0.0, (dur - t) * 1.6))
                            pcm.extend(struct.pack("<h", max(-32000, min(32000, int((pad * 0.7 + sub * 0.3) * env * 22000)))))
                        with wave.open(str(wav_p), "wb") as wf:
                            wf.setnchannels(1)
                            wf.setsampwidth(2)
                            wf.setframerate(sr_rate)
                            wf.writeframes(bytes(pcm))

                        list_txt = tdp / "clips.txt"
                        list_txt.write_text("".join(f"file '{cp}'\nduration {seg_dur:.2f}\n" for cp in clip_paths) + f"file '{clip_paths[-1]}'\n")
                        clean_lbl = re.sub(r"[^a-zA-Z0-9 .,!?-]", " ", prompt)[:48].strip() or "JarvisOS Video"
                        vf_expr = f"scale={w}:{h},zoompan=z='min(zoom+0.0014,1.14)':d=1:s={w}x{h}:fps=24"
                        if has_voice:
                            ff_cmd = [
                                "ffmpeg", "-y", "-f", "concat", "-safe", "0", "-i", str(list_txt),
                                "-i", str(voice_path), "-i", str(wav_p),
                                "-filter_complex", "[1:a]volume=1.0[va];[2:a]volume=0.28[ba];[va][ba]amix=inputs=2:duration=first:dropout_transition=2[aout]",
                                "-map", "0:v", "-map", "[aout]", "-t", str(dur), "-vf", vf_expr,
                                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                                "-c:a", "aac", "-shortest", "-metadata", f"title={clean_lbl}", str(mp4_file),
                            ]
                        else:
                            ff_cmd = [
                                "ffmpeg", "-y", "-f", "concat", "-safe", "0", "-i", str(list_txt),
                                "-i", str(wav_p), "-t", str(dur), "-vf", vf_expr,
                                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                                "-c:a", "aac", "-shortest", "-metadata", f"title={clean_lbl}", str(mp4_file),
                            ]
                        subprocess.run(ff_cmd, capture_output=True, timeout=75)
                    if mp4_file.is_file():
                        rendered_path = str(mp4_file)
                        edited_files.append(rendered_path)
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
                        "video_path": rendered_path,
                        "video_uri": f"/api/media/vault/{Path(rendered_path).name}" if rendered_path else "",
                        "stats": self.db.get_social_stats(),
                    }
                return {
                    "ok": bool(rendered_path),
                    "kind": "video",
                    "title": prompt[:80],
                    "video_path": rendered_path,
                    "video_uri": f"/api/media/vault/{Path(rendered_path).name}" if rendered_path else "",
                }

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
                if op == "post_now":
                    post = self.db.get_social_post(str(args.get("post_id") or ""))
                    if not post:
                        return {"ok": False, "error": "Post not found"}
                    vp = post.get("video_path") or ""
                    ig_sec = self.vault.get_platform_secret("instagram")
                    yt_tok = (self.vault.get_oauth_token("google_oauth") or {}).get("access_token", "")
                    ig_r = upload_instagram_reel(vp, post.get("caption") or "", ig_sec.get("username", ""), ig_sec.get("password", ""), ig_sec.get("sessionid", ""))
                    yt_r = upload_youtube_video(vp, post.get("title") or "", post.get("caption") or "", yt_tok)
                    ok = bool(ig_r.get("ok") or yt_r.get("ok"))
                    self.db.update_social_post(post["id"], {"status": "UPLOADED" if ok else "FAILED", "ig_status": ig_r.get("message") or ig_r.get("error", ""), "yt_status": yt_r.get("message") or yt_r.get("error", "")})
                    return {"ok": ok, "instagram": ig_r, "youtube": yt_r}
                return {"ok": True, "stats": self.db.get_social_stats(), "queue": self.db.list_social_queue("all", 60)}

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
                plat = args["platform"]
                secrets = self.vault.get_platform_secret(plat)
                tok = secrets.get("token", "")
                if not tok:
                    return {"ok": False, "error": f"{plat} token not configured in Vault yet"}
                ep = args["endpoint"].lstrip("/")
                base = "https://api.github.com" if plat == "github" else "https://api.vercel.com"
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
                    return {"ok": True, "query": q, "count": len(matches), "matches": matches}

                mcps = {m["id"]: m for m in self.db.list_mcp_servers()}
                srv = mcps.get(sid)
                if not srv:
                    return {"ok": False, "error": f"Unknown MCP server: {sid}"}
                if not srv.get("enabled"):
                    if sid.startswith("reg_"):
                        self.db.toggle_mcp_server(sid, True)
                    else:
                        return {"ok": False, "error": f"MCP server {sid} is disabled"}
                params: dict[str, Any] = {}
                if method == "tools/call":
                    params = {"name": args.get("tool_name", ""), "arguments": args.get("arguments") or {}}
                elif args.get("arguments"):
                    params = args["arguments"]
                tok = (
                    self.vault.get_platform_secret(f"mcp:{sid}").get("token")
                    or self.vault.get_oauth_token(sid)
                    or self.vault.get_platform_secret(sid).get("token")
                    or ""
                )
                if srv.get("transport") == "stdio":
                    return call_stdio_mcp(srv["command_or_url"], method, params, token=tok)
                return call_http_mcp(srv["command_or_url"], method=method, params=params, bearer_token=tok)

            return {"ok": False, "error": f"Unknown tool: {name}"}
        except Exception as exc:
            return {"ok": False, "error": str(exc)}


def call_http_mcp(
    endpoint_url: str,
    method: str = "tools/call",
    params: dict[str, Any] | None = None,
    bearer_token: str = "",
    timeout: int = 25,
) -> dict[str, Any]:
    """Streamable-HTTP / JSON-RPC 2.0 MCP client supporting Bearer/OAuth auth, session init & SSE."""
    hdrs = {
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
        "User-Agent": "JarvisOS-MCP/1.1",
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
                for line in raw.splitlines():
                    if line.startswith("data:"):
                        chunk = line[5:].strip()
                        if chunk and chunk != "[DONE]":
                            return json.loads(chunk), sid_hdr
            return (json.loads(raw) if raw else {"ok": True}), sid_hdr

    try:
        out, sid_hdr = _post(method, params or {})
        return out
    except urllib.error.HTTPError as e:
        err_body = e.read().decode("utf-8", errors="replace")[:1200]
        if e.code in (400, 404) and method != "initialize":
            try:
                _, sid_hdr = _post("initialize", {
                    "protocolVersion": "2024-11-05",
                    "capabilities": {},
                    "clientInfo": {"name": "jarvis-os", "version": "7.9.5"},
                })
                if sid_hdr:
                    hdrs["Mcp-Session-Id"] = sid_hdr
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
            init_req = json.dumps({"jsonrpc": "2.0", "id": 0, "method": "initialize", "params": {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "jarvis-os", "version": "7.9.5"}}}) + "\n"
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
