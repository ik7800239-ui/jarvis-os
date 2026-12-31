#!/usr/bin/env python3
"""JarvisOS Standalone Zero-Dependency Termux / Linux Bridge Server.

Runs inside Termux (`com.termux`) or AntiGem Linux userland on 127.0.0.1:18765
(auto-fallback 18765..18769) so it never collides with port 8765.
To give JarvisOS APK full Python, Git, Node, pkg/apt, `agy` CLI, file tools,
and live interactive PTY terminal streaming over localhost HTTP.
"""

from __future__ import annotations

import base64
import collections
import datetime
import fcntl
import fnmatch
import hashlib
import http.server
import html
import json
import os
import pty
import re
import secrets
import select
import shlex
import shutil
import signal
import socketserver
import sqlite3
import struct
import subprocess
import termios
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any


def _find_bin(name: str) -> str:
    extra = [
        str(Path.home() / ".local" / "bin" / name),
        f"/data/data/com.termux/files/usr/bin/{name}",
        f"/data/user/0/ai.antigem/files/usr/bin/{name}",
    ]
    found = shutil.which(name)
    if found:
        return found
    for cand in extra:
        if os.path.isfile(cand) and os.access(cand, os.X_OK):
            return cand
    return ""


class PtySession:
    def __init__(self, sid: str, shell: str, cwd: str, rows: int, cols: int) -> None:
        self.id = sid
        self.cwd = cwd
        self.buf: collections.deque[str] = collections.deque(maxlen=400)
        self.lock = threading.Lock()
        self.done = False
        self.exit_code = -1

        master, slave = pty.openpty()
        self.master_fd = master
        self.resize(rows, cols)

        env = os.environ.copy()
        env["TERM"] = "xterm-256color"
        local_bin = str(Path.home() / ".local" / "bin")
        if local_bin not in env.get("PATH", ""):
            env["PATH"] = f"{local_bin}:{env.get('PATH', '')}"

        def _child_setup() -> None:
            os.setsid()
            fcntl.ioctl(slave, termios.TIOCSCTTY, 0)

        self.proc = subprocess.Popen(
            [shell, "-i"],
            cwd=cwd,
            env=env,
            stdin=slave,
            stdout=slave,
            stderr=slave,
            preexec_fn=_child_setup,
            close_fds=True,
        )
        os.close(slave)
        threading.Thread(target=self._reader_loop, daemon=True).start()

    def _reader_loop(self) -> None:
        try:
            while True:
                rlist, _, _ = select.select([self.master_fd], [], [], 0.25)
                if rlist:
                    try:
                        data = os.read(self.master_fd, 4096)
                    except OSError:
                        break
                    if not data:
                        break
                    text = data.decode("utf-8", errors="replace")
                    with self.lock:
                        self.buf.append(text)
                if self.proc.poll() is not None:
                    # drain any remaining bytes briefly
                    while True:
                        r2, _, _ = select.select([self.master_fd], [], [], 0.05)
                        if not r2:
                            break
                        try:
                            d2 = os.read(self.master_fd, 4096)
                        except OSError:
                            break
                        if not d2:
                            break
                        with self.lock:
                            self.buf.append(d2.decode("utf-8", errors="replace"))
                    break
        finally:
            self.exit_code = self.proc.poll() if self.proc.poll() is not None else -1
            self.done = True
            try:
                os.close(self.master_fd)
            except OSError:
                pass
            self.master_fd = -1

    def write(self, text: str) -> None:
        if self.master_fd >= 0 and text:
            os.write(self.master_fd, text.encode("utf-8"))

    def drain(self) -> str:
        with self.lock:
            out = "".join(self.buf)
            self.buf.clear()
            return out

    def resize(self, rows: int, cols: int) -> None:
        if self.master_fd >= 0:
            ws = struct.pack("HHHH", max(8, rows), max(20, cols), 0, 0)
            try:
                fcntl.ioctl(self.master_fd, termios.TIOCSWINSZ, ws)
            except OSError:
                pass

    def kill(self) -> None:
        try:
            os.killpg(os.getpgid(self.proc.pid), signal.SIGKILL)
        except Exception:
            try:
                self.proc.kill()
            except Exception:
                pass
        try:
            self.proc.wait(timeout=1.5)
        except Exception:
            pass
        self.done = True


class BridgeState:
    def __init__(self) -> None:
        self.cwd = str(Path.home())
        self.tasks: dict[str, dict[str, Any]] = {}
        self.pty_sessions: dict[str, PtySession] = {}
        self.power_tags: set[str] = set()
        self.browser_rpc_url: str = ""
        self.browser_rpc_token: str = ""
        self.lock = threading.Lock()

    def resolve_path(self, raw: str, req_cwd: str = "") -> Path:
        base = Path(os.path.expanduser(req_cwd or self.cwd or str(Path.home())))
        s = (raw or "").strip()
        if not s or s == "~":
            return base
        p = Path(os.path.expanduser(s))
        return p if p.is_absolute() else (base / p)


def _run_power_cmd(bin_name: str) -> None:
    try:
        b = _find_bin(bin_name)
        if b:
            subprocess.run([b], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=3)
    except Exception:
        pass


def _power_acquire(tag: str) -> None:
    with STATE.lock:
        was_empty = len(STATE.power_tags) == 0
        STATE.power_tags.add(tag)
    if was_empty:
        threading.Thread(target=_run_power_cmd, args=("termux-wake-lock",), daemon=True).start()


def _power_release(tag: str = "", force_all: bool = False) -> None:
    with STATE.lock:
        if force_all:
            STATE.power_tags.clear()
        elif tag:
            STATE.power_tags.discard(tag)
        now_empty = len(STATE.power_tags) == 0
    if now_empty:
        threading.Thread(target=_run_power_cmd, args=("termux-wake-unlock",), daemon=True).start()


STATE = BridgeState()


def run_shell_command(cmd: str, req_cwd: str = "", timeout_sec: int = 45, background: bool = False) -> dict[str, Any]:
    work_dir = STATE.resolve_path(req_cwd)
    if not work_dir.is_dir():
        work_dir = Path.home()
    shell = _find_bin("bash") or _find_bin("sh") or "/system/bin/sh"

    env = os.environ.copy()
    path_segs = [
        str(Path.home() / ".local" / "bin"),
        "/data/data/com.termux/files/usr/bin",
        "/data/user/0/ai.antigem/files/usr/bin",
        env.get("PATH", ""),
    ]
    env["PATH"] = ":".join(p for p in path_segs if p)

    if background:
        tid = "task-" + uuid.uuid4().hex[:8]
        proc = subprocess.Popen(
            [shell, "-lc", cmd],
            cwd=str(work_dir),
            env=env,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
        )
        rec: dict[str, Any] = {
            "id": tid,
            "command": cmd,
            "cwd": str(work_dir),
            "proc": proc,
            "logs": collections.deque(maxlen=400),
            "done": False,
            "exit_code": -1,
        }
        STATE.tasks[tid] = rec

        def _watch() -> None:
            try:
                assert proc.stdout is not None
                for ln in proc.stdout:
                    rec["logs"].append(ln.rstrip("\n"))
                rec["exit_code"] = proc.wait()
            finally:
                rec["done"] = True

        threading.Thread(target=_watch, daemon=True).start()
        return {"ok": True, "background": True, "task_id": tid, "cwd": str(work_dir), "output": f"Started background task {tid}"}

    marker = "__JARVIS_CWD__="
    wrapped = f"{cmd}\n__JRC=$?\nprintf '\\n{marker}%s\\n' \"$PWD\"\nexit $__JRC"
    try:
        proc = subprocess.run(
            [shell, "-lc", wrapped],
            cwd=str(work_dir),
            env=env,
            capture_output=True,
            text=True,
            timeout=max(2, min(180, timeout_sec)),
        )
        combined = ((proc.stdout or "") + ("\n" + proc.stderr if proc.stderr else "")).strip()
        lines = []
        new_cwd = str(work_dir)
        for ln in combined.splitlines():
            if ln.startswith(marker):
                cand = ln[len(marker):].strip()
                if cand and os.path.isdir(cand):
                    new_cwd = cand
                    STATE.cwd = new_cwd
            else:
                lines.append(ln)
        return {
            "ok": proc.returncode == 0,
            "command": cmd,
            "exit_code": proc.returncode,
            "cwd": new_cwd,
            "output": "\n".join(lines).strip(),
        }
    except subprocess.TimeoutExpired as exc:
        return {
            "ok": False,
            "command": cmd,
            "exit_code": -1,
            "timed_out": True,
            "cwd": str(work_dir),
            "output": ((exc.stdout or b"").decode("utf-8", errors="replace") if isinstance(exc.stdout, bytes) else (exc.stdout or "")) + f"\n[Timed out after {timeout_sec}s]",
        }


def execute_tool(tool: str, args: dict[str, Any]) -> dict[str, Any]:
    req_cwd = str(args.get("cwd") or "")
    if tool == "read_file":
        p = STATE.resolve_path(str(args.get("path", "")), req_cwd)
        if not p.is_file():
            return {"ok": False, "error": f"File not found: {p}"}
        lines = p.read_text(encoding="utf-8", errors="replace").splitlines()
        s = max(1, int(args.get("start_line") or 1))
        e = min(len(lines), int(args.get("end_line") or (s + 240)))
        chunk = "\n".join(f"{i}: {lines[i - 1]}" for i in range(s, e + 1))
        return {"ok": True, "path": str(p), "total_lines": len(lines), "content": chunk[:24000]}

    if tool == "write_file":
        p = STATE.resolve_path(str(args.get("path", "")), req_cwd)
        content = str(args.get("content", ""))
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content, encoding="utf-8")
        return {"ok": True, "written": str(p), "bytes": len(content.encode("utf-8"))}

    if tool == "edit_file":
        p = STATE.resolve_path(str(args.get("path", "")), req_cwd)
        if not p.is_file():
            return {"ok": False, "error": f"File not found: {p}"}
        raw = p.read_text(encoding="utf-8", errors="replace")
        target = str(args.get("target", ""))
        if target not in raw:
            return {"ok": False, "error": f"Target text not found in {p}"}
        p.write_text(raw.replace(target, str(args.get("replacement", "")), 1), encoding="utf-8")
        return {"ok": True, "edited": str(p)}

    if tool == "multi_edit":
        p = STATE.resolve_path(str(args.get("path", "")), req_cwd)
        if not p.is_file():
            return {"ok": False, "error": f"File not found: {p}"}
        edits = args.get("edits") or []
        if not isinstance(edits, list) or not edits:
            return {"ok": False, "error": "edits must be a non-empty list"}
        raw = p.read_text(encoding="utf-8", errors="replace")
        upd = raw
        for idx, ed in enumerate(edits):
            t = str(ed.get("target", "")) if isinstance(ed, dict) else ""
            r = str(ed.get("replacement", "")) if isinstance(ed, dict) else ""
            if not t or t not in upd:
                return {"ok": False, "error": f"Edit #{idx} target not found in {p}"}
            upd = upd.replace(t, r, 1)
        p.write_text(upd, encoding="utf-8")
        return {"ok": True, "edited": str(p), "edits_applied": len(edits), "bytes": len(upd.encode("utf-8"))}

    if tool == "find_files":
        root = STATE.resolve_path(str(args.get("root", "")), req_cwd)
        if not root.exists():
            return {"ok": False, "error": f"Path not found: {root}"}
        skip = {".git", "node_modules", "__pycache__", "build", ".gradle", "dist", ".venv"}
        exts = {("." + e.strip().lstrip(".").lower()) for e in str(args.get("ext", "")).split(",") if e.strip()}
        pat = str(args.get("pattern", "")).strip().lower()
        cap = max(1, min(300, int(args.get("max_results") or 80)))
        hits = []
        if root.is_file():
            st = root.stat()
            hits.append((st.st_mtime, {"path": str(root), "size": st.st_size, "mtime": round(st.st_mtime, 1)}))
        else:
            for p in root.rglob("*"):
                if any(part in skip for part in p.parts) or not p.is_file():
                    continue
                if exts and p.suffix.lower() not in exts:
                    continue
                rel = str(p.relative_to(root))
                if pat:
                    if ("*" in pat or "?" in pat):
                        if not (fnmatch.fnmatch(p.name.lower(), pat) or fnmatch.fnmatch(rel.lower(), pat)):
                            continue
                    elif pat not in rel.lower():
                        continue
                try:
                    st = p.stat()
                    hits.append((st.st_mtime, {"path": str(p), "rel": rel, "size": st.st_size, "mtime": round(st.st_mtime, 1)}))
                except Exception:
                    continue
        hits.sort(key=lambda x: x[0], reverse=True)
        return {"ok": True, "root": str(root), "count": min(len(hits), cap), "files": [x[1] for x in hits[:cap]]}

    if tool == "code_symbols":
        tgt = STATE.resolve_path(str(args.get("path", "")), req_cwd)
        if not tgt.exists():
            return {"ok": False, "error": f"Path not found: {tgt}"}
        skip = {".git", "node_modules", "__pycache__", "build", ".gradle", "dist", ".venv"}
        exts = {".py", ".java", ".kt", ".js", ".ts", ".tsx", ".jsx", ".go", ".rs", ".c", ".cpp", ".h", ".html", ".sh"}
        rxs = [
            re.compile(r"^\s*(async\s+def|def|class)\s+([A-Za-z_][A-Za-z0-9_]*)\b"),
            re.compile(r"^\s*(?:export\s+)?(?:default\s+)?(?:async\s+)?(function\*?|class|interface|type|enum)\s+([A-Za-z_$][A-Za-z0-9_$]*)\b"),
            re.compile(r"^\s*(?:export\s+)?(?:const|let)\s+([A-Za-z_$][A-Za-z0-9_$]*)\s*=\s*(?:async\s*)?(?:\([^)]*\)|[A-Za-z_$][A-Za-z0-9_$]*)\s*=>"),
            re.compile(r"^\s*(?:(?:public|private|protected|static|final|abstract|synchronized|override|suspend)\s+)+(?:class|interface|enum|object|fun|[A-Za-z0-9_<>\[\],.?]+)\s+([A-Za-z_][A-Za-z0-9_]*)\s*\("),
        ]
        q = str(args.get("query", "")).strip().lower()
        files = [tgt] if tgt.is_file() else [p for p in sorted(tgt.rglob("*")) if p.is_file() and p.suffix.lower() in exts and not any(k in skip for k in p.parts)][:150]
        syms = []
        for f in files:
            for idx, ln in enumerate(f.read_text(encoding="utf-8", errors="ignore").splitlines(), 1):
                s = ln.strip()
                if not s or s.startswith(("//", "#", "/*", "*")):
                    continue
                if any(rx.match(ln) for rx in rxs):
                    sig = re.sub(r"\s+", " ", s)[:110]
                    if not q or q in sig.lower() or q in str(f).lower():
                        syms.append(f"{f}:{idx} | {sig}")
                        if len(syms) >= 120:
                            return {"ok": True, "target": str(tgt), "count": len(syms), "symbols": syms}
        return {"ok": True, "target": str(tgt), "count": len(syms), "symbols": syms}

    if tool == "git_tool":
        rp = str(STATE.resolve_path(str(args.get("repo_path", "")), req_cwd))
        op = str(args.get("op", "status")).strip().lower()
        extra = str(args.get("args", "")).strip()
        qrp = shlex.quote(rp)
        cmds = {
            "status": f"git -C {qrp} status -sb",
            "diff": f"git -C {qrp} diff --stat && git -C {qrp} diff {extra}".strip(),
            "log": f"git -C {qrp} log --oneline -n 20 {extra}".strip(),
            "branch": f"git -C {qrp} branch -vv {extra}".strip(),
            "checkout": f"git -C {qrp} checkout {extra}".strip(),
            "stash": f"git -C {qrp} stash {extra}".strip(),
            "pull": f"git -C {qrp} pull --ff-only",
            "commit": f"git -C {qrp} add -A && git -C {qrp} commit -m {shlex.quote(str(args.get('message') or 'Update via JarvisOS'))}",
        }
        if op not in cmds:
            return {"ok": False, "error": f"Unsupported git op: {op}"}
        res = run_shell_command(cmds[op], req_cwd=rp, timeout_sec=60)
        return {"op": op, **res}

    if tool == "project_check":
        proj = STATE.resolve_path(str(args.get("path", "")), req_cwd)
        if not proj.is_dir():
            proj = proj.parent
        explicit = str(args.get("cmd", "")).strip()
        stack = "custom"
        cmd = explicit
        if not cmd:
            if (proj / "core" / "tests").is_dir() and (proj / "core" / "jarvis_os_core").is_dir():
                stack, cmd = "python_jarvis_core", "PYTHONPATH=core python3 -m unittest discover -s core/tests -v"
            elif (proj / "package.json").is_file():
                pm = "npm" if (proj / "package-lock.json").is_file() else "pnpm"
                stack, cmd = f"node_{pm}", f"{pm} test"
            elif (proj / "Cargo.toml").is_file():
                stack, cmd = "rust_cargo", "cargo check --message-format=short"
            elif (proj / "go.mod").is_file():
                stack, cmd = "golang", "go test ./..."
            elif (proj / "android-app" / "build.py").is_file():
                stack, cmd = "android_apk", "python3 android-app/build.py"
            else:
                stack, cmd = "python_compileall", "python3 -m compileall -q ."
        res = run_shell_command(cmd, req_cwd=str(proj), timeout_sec=120)
        return {"detected_stack": stack, **res}

    if tool == "list_files":
        d = STATE.resolve_path(str(args.get("path", "")), req_cwd)
        if not d.is_dir():
            return {"ok": False, "error": f"Not a directory: {d}"}
        children = sorted(d.iterdir(), key=lambda x: (not x.is_dir(), x.name.lower()))[:150]
        entries = [
            {"name": c.name, "path": str(c), "isDir": c.is_dir(), "size": c.stat().st_size if c.is_file() else 0}
            for c in children
        ]
        return {"ok": True, "cwd": str(d), "entries": entries}

    if tool == "grep_search":
        root = STATE.resolve_path(str(args.get("root", "")), req_cwd)
        pat = str(args.get("pattern", ""))
        if not root.exists() or not pat:
            return {"ok": False, "error": f"Invalid root or pattern: {root}"}
        rx = re.compile(pat)
        matches = []
        for p in root.rglob("*"):
            if not p.is_file() or any(part in (".git", "node_modules", "__pycache__", "build") for part in p.parts):
                continue
            try:
                for idx, line in enumerate(p.read_text(encoding="utf-8", errors="ignore").splitlines(), 1):
                    if rx.search(line):
                        matches.append(f"{p}:{idx}: {line.strip()[:160]}")
                        if len(matches) >= 60:
                            return {"ok": True, "matches": matches}
            except Exception:
                continue
        return {"ok": True, "matches": matches}

    if tool == "run_command":
        return run_shell_command(
            cmd=str(args.get("command", "")),
            req_cwd=req_cwd,
            timeout_sec=int(args.get("timeout_sec") or 45),
            background=bool(args.get("background", False)),
        )

    if tool == "manage_task":
        act = str(args.get("action", "list"))
        tid = str(args.get("task_id", ""))
        if act == "list":
            arr = [
                {"id": k, "command": v["command"], "cwd": v["cwd"], "done": v["done"], "exit_code": v["exit_code"]}
                for k, v in STATE.tasks.items()
            ]
            return {"ok": True, "tasks": arr}
        rec = STATE.tasks.get(tid)
        if not rec:
            return {"ok": False, "error": f"Unknown task: {tid}"}
        if act in ("status", "logs"):
            return {"ok": True, "id": tid, "done": rec["done"], "exit_code": rec["exit_code"], "output": "\n".join(rec["logs"])}
        if act == "kill":
            rec["proc"].kill()
            rec["done"] = True
            return {"ok": True, "killed": tid}
        if act == "send_input" and rec["proc"].stdin:
            rec["proc"].stdin.write(str(args.get("input", "")) + "\n")
            rec["proc"].stdin.flush()
            return {"ok": True}

    if tool == "browser_action":
        if getattr(STATE, "browser_rpc_url", ""):
            try:
                b_req = urllib.request.Request(
                    STATE.browser_rpc_url,
                    data=json.dumps({
                        "op": str(args.get("op") or "snapshot"),
                        "url": str(args.get("url") or ""),
                        "ref": str(args.get("ref") or ""),
                        "text": str(args.get("text") or ""),
                        "script": str(args.get("script") or ""),
                    }).encode("utf-8"),
                    headers={
                        "Content-Type": "application/json",
                        "X-Jarvis-Token": str(getattr(STATE, "browser_rpc_token", "")),
                    },
                    method="POST",
                )
                with urllib.request.urlopen(b_req, timeout=32) as br:
                    return json.loads(br.read().decode("utf-8", "replace") or "{}")
            except Exception as bex:
                return {"ok": False, "error": f"GeckoView RPC error: {bex}"}
        try:
            sys_core = Path.home() / "projects" / "jarvis-os" / "core"
            if not sys_core.is_dir():
                sys_core = Path("/usr/lib/jarvis-os")
            if sys_core.is_dir() and str(sys_core) not in sys.path:
                sys.path.insert(0, str(sys_core))
            from jarvis_os_core.tools import AutonomousBrowserController  # type: ignore
            br_ctrl = AutonomousBrowserController()
            return br_ctrl.action(
                op=str(args.get("op") or "snapshot"),
                url=str(args.get("url") or ""),
                ref=str(args.get("ref") or ""),
                text=str(args.get("text") or ""),
                script=str(args.get("script") or ""),
            )
        except Exception as exc:
            return {"ok": False, "error": f"Browser action unavailable: {exc}"}

    if tool == "mcp_call":
        sid = str(args.get("server_id") or "")
        cmd_u = str(args.get("command_or_url") or "")
        method = str(args.get("method") or "tools/call")
        tok = str(args.get("token") or "")
        tool_name = str(args.get("tool_name") or "")
        m_args = args.get("arguments") or {}
        if method == "search" or sid == "search":
            q = (tool_name or str(m_args.get("query") or sid)).lower().strip()
            hits = []
            seen_h: set[str] = set()
            for item in _load_cached_bridge_mcps():
                mid = str(item.get("id") or "")
                hay = f"{mid} {item.get('name', '')} {item.get('command_or_url', '')} {item.get('description', '')}".lower()
                if not q or q == "search" or q in hay:
                    if mid and mid not in seen_h:
                        seen_h.add(mid)
                        hits.append({"server_id": mid, "name": item.get("name", mid), "transport": item.get("transport", "http"), "command_or_url": item.get("command_or_url", "")})
                if len(hits) >= 25:
                    break
            live_matches: list[dict[str, Any]] = []
            if q and q != "search" and (m_args.get("live") or len(hits) < 6):
                try:
                    sys_core = Path.home() / "projects" / "jarvis-os" / "core"
                    if not sys_core.is_dir():
                        sys_core = Path("/usr/lib/jarvis-os")
                    if sys_core.is_dir() and str(sys_core) not in sys.path:
                        sys.path.insert(0, str(sys_core))
                    from jarvis_os_core.tools import search_universal_mcp_universe  # type: ignore
                    live_matches = list(search_universal_mcp_universe(q, limit_per_source=4).get("items") or [])[:12]
                except Exception:
                    live_matches = []
            return {"ok": True, "query": q, "count": len(hits), "matches": hits, "live_matches": live_matches}
        b = collect_local_device_bundle_standalone()
        tr = ""
        if not cmd_u:
            for m in _load_cached_bridge_mcps():
                mid = str(m.get("id") or "")
                mname = str(m.get("name") or "")
                if sid.lower() in (mid.lower(), mname.lower()) or (sid and sid.lower() in mid.lower()):
                    sid = mid
                    cmd_u = str(m.get("command_or_url") or "")
                    tr = str(m.get("transport") or "")
                    if not tok:
                        tok = str(m.get("token") or "")
                    break
        if not cmd_u:
            for m in (b.get("mcp_servers") or []):
                if m.get("id") == sid:
                    cmd_u = str(m.get("command_or_url") or "")
                    tr = str(m.get("transport") or "")
                    break
        if not tok:
            toks_m = b.get("mcp_tokens") or {}
            tok = str(toks_m.get(sid) or "")
            if not tok and ("hf" in sid or "hfspace" in cmd_u or "huggingface" in cmd_u):
                tok = str(toks_m.get("huggingface") or "")
        if not cmd_u:
            return {"ok": False, "error": f"Unknown MCP server/command in bridge: {sid}"}
        params = {"name": tool_name, "arguments": m_args} if method == "tools/call" else m_args
        if tr == "companion_mcp" or cmd_u.startswith("mcp://"):
            return {"ok": False, "error": "Companion Android ContentProvider MCP is directly handled inside the JarvisOS / JARVIS AI Android apps."}
        if tr == "http" or cmd_u.startswith(("http://", "https://", "openapi://", "hfmodel://", "kaggle://", "colab://")):
            return _call_bridge_http_mcp(cmd_u, method=method, params=params, bearer_token=tok)
        env = os.environ.copy()
        if tok:
            env["MCP_TOKEN"] = tok
            env["API_KEY"] = tok
            env["ACCESS_TOKEN"] = tok
            env["HF_TOKEN"] = tok
            env["PIXVERSE_OPENAPI_KEY"] = tok
            env["GITHUB_PERSONAL_ACCESS_TOKEN"] = tok
        _power_acquire(f"mcp:{sid}")
        proc = subprocess.Popen(cmd_u, shell=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env)
        try:
            assert proc.stdin is not None and proc.stdout is not None
            if method != "initialize":
                proc.stdin.write(json.dumps({"jsonrpc": "2.0", "id": 0, "method": "initialize", "params": {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "jarvis-os", "version": "8.3.7"}}}) + "\n")
                proc.stdin.flush()
                proc.stdout.readline()
                proc.stdin.write(json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}) + "\n")
                proc.stdin.flush()
            proc.stdin.write(json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": params}) + "\n")
            proc.stdin.flush()
            line = proc.stdout.readline()
            return json.loads(line) if line.strip() else {"ok": False, "error": "No JSON-RPC response from stdio MCP"}
        except Exception as exc:
            return {"ok": False, "error": str(exc)}
        finally:
            try:
                proc.terminate()
            except Exception:
                pass
            _power_release(f"mcp:{sid}")

    if tool == "use_skill_plugin":
        return _handle_bridge_skill_plugin(args)

    core_mod = _try_import_jarvis_core()
    if tool == "ffmpeg_video":
        if core_mod is not None:
            try:
                from jarvis_os_core.video_engine import ffmpeg_video_tool  # type: ignore
                return ffmpeg_video_tool(
                    op=str(args.get("op") or "probe"),
                    args=dict(args or {}),
                    out_dir=Path.home() / ".jarvis-os" / "media_vault",
                )
            except Exception:
                pass
        op = str(args.get("op") or "probe").strip().lower()
        in_p = str(args.get("input_path") or "").strip()
        out_p = str(args.get("output_path") or "").strip()
        ff = _find_bin("ffmpeg")
        if not ff:
            return {"ok": False, "error": "ffmpeg not installed. In Termux run: pkg install -y ffmpeg python && pip install edge-tts pillow"}
        if op == "probe" and in_p:
            ffp = _find_bin("ffprobe") or ff
            cmd_p = [ffp, "-v", "quiet", "-print_format", "json", "-show_format", "-show_streams", in_p] if ffp.endswith("ffprobe") else [ff, "-i", in_p]
            pr = subprocess.run(cmd_p, capture_output=True, text=True, timeout=20)
            return {"ok": pr.returncode == 0 or ("Stream #" in (pr.stderr or "")), "output": ((pr.stdout or "") + "\n" + (pr.stderr or "")).strip()[:4000]}
        if in_p and out_p:
            if op == "crop_vertical":
                r = subprocess.run([ff, "-y", "-i", in_p, "-vf", "scale=1080:1920:force_original_aspect_ratio=increase,crop=1080:1920,fps=30", "-c:v", "libx264", "-preset", "fast", "-crf", "22", "-c:a", "aac", out_p], capture_output=True, text=True, timeout=180)
                return {"ok": r.returncode == 0 and Path(out_p).is_file(), "output_path": out_p, "error": (r.stderr or "")[-600:]}
            if op == "trim":
                st = str(args.get("start_sec") or 0)
                du = str(args.get("duration_sec") or 15)
                r = subprocess.run([ff, "-y", "-ss", st, "-t", du, "-i", in_p, "-c:v", "libx264", "-preset", "fast", "-crf", "22", "-c:a", "aac", out_p], capture_output=True, text=True, timeout=120)
                return {"ok": r.returncode == 0 and Path(out_p).is_file(), "output_path": out_p, "error": (r.stderr or "")[-600:]}
        return {"ok": False, "error": f"Standalone bridge ffmpeg_video op '{op}' needs jarvis_os_core or valid input_path/output_path"}

    if tool == "remove_video_watermark" and core_mod is not None:
        try:
            _, _, tools_c = core_mod
            return tools_c.execute("remove_video_watermark", args, thread_id="bridge", turn_msg_id="bridge", edited_files=[], default_cwd=req_cwd)
        except Exception as exc:
            return {"ok": False, "error": str(exc)}
    if core_mod is not None and tool in ("create_video", "social_campaign", "platform_action", "hot_gate", "spawn_swarm"):
        try:
            db_c, vault_c, tools_c = core_mod
            return tools_c.execute(tool, args, thread_id="bridge", turn_msg_id="bridge", edited_files=[], default_cwd=req_cwd)
        except Exception as exc:
            return {"ok": False, "error": str(exc)}

    return {"ok": False, "error": f"Unsupported bridge tool: {tool}"}


def _cache_file_path() -> Path:
    return Path.home() / ".jarvis-bridge" / "mcps_cache.json"


def _load_cached_bridge_mcps() -> list[dict[str, Any]]:
    p = _cache_file_path()
    out: list[dict[str, Any]] = []
    if p.is_file():
        try:
            arr = json.loads(p.read_text(encoding="utf-8", errors="ignore"))
            if isinstance(arr, list):
                out.extend([x for x in arr if isinstance(x, dict)])
        except Exception:
            pass
    try:
        b = collect_local_device_bundle_standalone()
        toks = b.get("mcp_tokens") or {}
        seen = {str(x.get("id") or "") for x in out}
        for m in (b.get("mcp_servers") or []):
            sid = str(m.get("id") or "")
            if sid and sid not in seen:
                seen.add(sid)
                out.append({**m, "token": m.get("token") or toks.get(sid, "")})
    except Exception:
        pass
    return out


def _save_cached_bridge_mcps(entries: list[dict[str, Any]]) -> None:
    if not entries:
        return
    try:
        p = _cache_file_path()
        p.parent.mkdir(parents=True, exist_ok=True)
        by_id: dict[str, dict[str, Any]] = {}
        for old in _load_cached_bridge_mcps():
            oid = str(old.get("id") or "")
            if oid:
                by_id[oid] = old
        for cur in entries:
            cid = str(cur.get("id") or "")
            if cid:
                prev = by_id.get(cid) or {}
                by_id[cid] = {**prev, **cur, "token": cur.get("token") or prev.get("token") or ""}
        p.write_text(json.dumps(list(by_id.values())[:200], ensure_ascii=False), encoding="utf-8")
    except Exception:
        pass


def _detect_bridge_env() -> str:
    forced = str(os.environ.get("JARVIS_BRIDGE_ENV") or "").strip().lower()
    if forced:
        return forced
    h = str(Path.home()).replace("\\", "/")
    if h.startswith(("/data/user/0/ai.antigem/files/home", "/data/data/ai.antigem/files/home")):
        return "antigem"
    if h.startswith(("/data/data/com.termux/files/home", "/data/user/0/com.termux/files/home")):
        return "termux"
    if "com.israil.jarvisos" in h:
        return "jarvis_builtin"
    return "linux_bridge"


def sync_agy_mcp_config(extra_mcps: list[dict[str, Any]] | None = None, bridge_url: str = "") -> list[str]:
    """Populate ~/.gemini/config/mcp_config.json & ~/.gemini/antigravity/mcp_config.json cleanly without colliding with AntiGem."""
    if _detect_bridge_env() == "antigem":
        # Never mutate AntiGem's live MCP config from jarvis_bridge.py so AntiGem stays 100% isolated.
        return []
    home = Path.home()
    if extra_mcps:
        _save_cached_bridge_mcps(extra_mcps)
    merged_mcps = extra_mcps or _load_cached_bridge_mcps()
    resolved = (bridge_url or "").strip()
    if not resolved:
        uf = home / ".jarvis-bridge" / "url"
        if uf.is_file():
            try:
                resolved = uf.read_text(encoding="utf-8", errors="ignore").strip()
            except Exception:
                pass
    if not resolved:
        resolved = "http://127.0.0.1:18775"
    mcp_ep = resolved.rstrip("/")
    if not mcp_ep.endswith("/mcp"):
        mcp_ep += "/mcp"

    targets = [
        home / ".gemini" / "config" / "mcp_config.json",
        home / ".gemini" / "antigravity" / "mcp_config.json",
    ]
    written: list[str] = []
    for cfg_path in targets:
        try:
            cfg_path.parent.mkdir(parents=True, exist_ok=True)
            data: dict[str, Any] = {}
            if cfg_path.is_file() and cfg_path.stat().st_size > 0:
                try:
                    loaded = json.loads(cfg_path.read_text(encoding="utf-8", errors="ignore"))
                    if isinstance(loaded, dict):
                        data = loaded
                except Exception:
                    data = {}
            servers = data.get("mcpServers")
            if not isinstance(servers, dict):
                servers = {}
            for _stale_id in ("heygen", "invideo", "ghostviral", "varg", "varg_skills", "pictory", "stitch"):
                _existing = servers.get(_stale_id)
                if isinstance(_existing, dict):
                    _hdrs = _existing.get("headers") if isinstance(_existing.get("headers"), dict) else {}
                    if not any(str(v).strip() for v in _hdrs.values()):
                        servers.pop(_stale_id, None)
            hf_shared_tok = ""
            for ent in merged_mcps:
                if str(ent.get("id") or "").strip() == "huggingface" and str(ent.get("token") or "").strip():
                    hf_shared_tok = str(ent.get("token") or "").strip()
                    break
            servers["jarvis_os"] = {"serverUrl": mcp_ep, "disabled": False}
            for ent in merged_mcps[:60]:
                sid = str(ent.get("id") or "").strip()
                tr = str(ent.get("transport") or "http").strip().lower()
                cu = str(ent.get("command_or_url") or "").strip()
                tok = str(ent.get("token") or "").strip()
                auth_t = str(ent.get("auth_type") or "").strip().lower()
                if not tok and hf_shared_tok and ("hf" in sid or "mcp-hfspace" in cu or "huggingface" in cu):
                    tok = hf_shared_tok
                if not sid or not cu or tr == "builtin":
                    continue
                if tr == "http" and cu.startswith(("http://", "https://")):
                    if not tok and auth_t and auth_t != "none":
                        continue
                    rec: dict[str, Any] = {"serverUrl": cu, "disabled": False}
                    if tok:
                        rec["headers"] = {"Authorization": f"Bearer {tok}"}
                    servers[sid] = rec
                elif tr == "stdio":
                    try:
                        argv = shlex.split(cu)
                    except Exception:
                        argv = cu.split()
                    if argv:
                        dl_dir = "/sdcard/Download" if os.path.isdir("/sdcard/Download") else str(home / "Downloads")
                        if "mcp-hfspace" in cu or "hfspace" in sid:
                            argv = [f"--work-dir={dl_dir}" if a.startswith("--work-dir=") else a for a in argv]
                            if not any(a.startswith("--work-dir") for a in argv):
                                argv.append(f"--work-dir={dl_dir}")
                        rs: dict[str, Any] = {"command": argv[0], "args": argv[1:], "disabled": False}
                        env_s: dict[str, str] = {}
                        if "mcp-hfspace" in cu or "hfspace" in sid:
                            env_s["MCP_HF_WORK_DIR"] = dl_dir
                        if tok:
                            env_s.update({"MCP_TOKEN": tok, "API_KEY": tok, "ACCESS_TOKEN": tok})
                            if "hf" in sid or "hfspace" in cu or "huggingface" in cu:
                                env_s["HF_TOKEN"] = tok
                            if "pixverse" in sid or "pixverse" in cu:
                                env_s["PIXVERSE_OPENAPI_KEY"] = tok
                        if env_s:
                            rs["env"] = env_s
                        servers[sid] = rs
            data["mcpServers"] = servers
            new_raw = json.dumps(data, indent=2, ensure_ascii=False)
            old_raw = cfg_path.read_text(encoding="utf-8", errors="ignore") if cfg_path.is_file() else ""
            if new_raw != old_raw:
                tmp = cfg_path.with_suffix(".tmp")
                tmp.write_text(new_raw, encoding="utf-8")
                os.replace(tmp, cfg_path)
            written.append(str(cfg_path))
        except Exception:
            continue

    cfg_main = home / ".gemini" / "config" / "config.json"
    try:
        cfg_main.parent.mkdir(parents=True, exist_ok=True)
        cur: dict[str, Any] = {}
        if cfg_main.is_file() and cfg_main.stat().st_size > 0:
            try:
                loaded_c = json.loads(cfg_main.read_text(encoding="utf-8", errors="ignore"))
                if isinstance(loaded_c, dict):
                    cur = loaded_c
            except Exception:
                cur = {}
        us = cur.get("userSettings") if isinstance(cur.get("userSettings"), dict) else {}
        gpg = us.get("globalPermissionGrants") if isinstance(us.get("globalPermissionGrants"), dict) else {}
        allow = list(gpg.get("allow") or [])
        if "mcp(*)" not in allow:
            allow.append("mcp(*)")
            gpg["allow"] = allow
            us["globalPermissionGrants"] = gpg
            cur["userSettings"] = us
            cfg_main.write_text(json.dumps(cur, indent=2, ensure_ascii=False), encoding="utf-8")
    except Exception:
        pass
    return written


def _call_bridge_http_mcp(url: str, method: str = "tools/call", params: dict[str, Any] | None = None, bearer_token: str = "") -> dict[str, Any]:
    if str(url or "").startswith(("openapi://", "hfmodel://", "kaggle://", "colab://")):
        for core_cand in (str(Path.home() / "projects" / "jarvis-os" / "core"), "/usr/lib/jarvis-os"):
            if os.path.isdir(core_cand) and core_cand not in sys.path:
                sys.path.insert(0, core_cand)
        try:
            from jarvis_os_core.tools import call_http_mcp as _core_http_mcp  # type: ignore
            return _core_http_mcp(url, method=method, params=params, bearer_token=bearer_token)
        except Exception as exc:
            return {"ok": False, "error": f"OpenAPI/HF adapter unavailable: {exc}"}
    low_u = (url or "").lower()
    is_strict = any(h in low_u for h in ("heygen.com", "invideo.io", "varg.ai", "ghostviralai.com", "pictory.ai"))
    hdrs = {
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
        "User-Agent": "GeminiCLI/1.0" if is_strict else "JarvisOS/8.4.6",
    }
    if bearer_token:
        hdrs["Authorization"] = f"Bearer {bearer_token}"
    def _post_rpc(m: str, p: dict[str, Any] | None) -> tuple[int, str, str]:
        payload = json.dumps({"jsonrpc": "2.0", "id": 1, "method": m, "params": p or {}}).encode("utf-8")
        req = urllib.request.Request(url, data=payload, headers=hdrs, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=25) as r:
                sid_h = r.headers.get("Mcp-Session-Id") or r.headers.get("mcp-session-id") or ""
                return r.status, r.read().decode("utf-8", errors="replace"), sid_h
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode("utf-8", errors="replace"), ""
    cinfo = {"name": "gemini-cli", "version": "1.0.0"} if is_strict else {"name": "jarvis-os", "version": "8.4.6"}
    code, body, _ = _post_rpc(method, params)
    if (code in (400, 404, 405, 406) or ('"error"' in body and ("session" in body.lower() or "-32000" in body or "-32600" in body))) and method != "initialize":
        _, _, sess = _post_rpc("initialize", {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": cinfo})
        if sess:
            hdrs["Mcp-Session-Id"] = sess
        _post_rpc("notifications/initialized", {})
        code, body, _ = _post_rpc(method, params)
    for ln in reversed(body.splitlines()):
        s = ln.strip()
        if s.startswith("data:"):
            s = s[5:].strip()
        if s.startswith("{"):
            try:
                return json.loads(s)
            except Exception:
                pass
    return {"ok": code < 400, "status": code, "raw": body[:2000]}


def _try_import_jarvis_core() -> Any:
    import sys
    for cand in (str(Path.home() / "projects" / "jarvis-os" / "core"), "/usr/lib/jarvis-os"):
        if os.path.isdir(cand) and cand not in sys.path:
            sys.path.insert(0, cand)
    try:
        from jarvis_os_core.db import JarvisDatabase
        from jarvis_os_core.vault import SecretVault
        from jarvis_os_core.tools import ToolExecutor
        d = JarvisDatabase()
        v = SecretVault()
        return d, v, ToolExecutor(d, v)
    except Exception:
        return None


def _handle_bridge_skill_plugin(args: dict[str, Any]) -> dict[str, Any]:
    core_mod = _try_import_jarvis_core()
    if core_mod is not None:
        try:
            _, _, tools_c = core_mod
            return tools_c.execute("use_skill_plugin", args, thread_id="bridge", turn_msg_id="bridge", edited_files=[])
        except Exception:
            pass
    op = str(args.get("op") or "search").lower()
    q = str(args.get("query") or args.get("item_id") or "").lower().strip()
    roots = [Path.home() / ".agents" / "skills", Path.home() / ".agents" / "plugins", Path.home() / ".agents" / "agents", Path.home() / ".jarvis-tools"]
    matches = []
    for rt in roots:
        if not rt.is_dir():
            continue
        for entry in rt.iterdir():
            if not q or q in entry.name.lower():
                matches.append({"name": entry.name, "path": str(entry)})
            if op in ("load", "activate") and q and q == entry.name.lower():
                for fn in (entry / "SKILL.md", entry / "README.md", entry / ".claude-plugin" / "plugin.json", entry):
                    if fn.is_file():
                        return {"ok": True, "name": entry.name, "path": str(fn), "content": fn.read_text(encoding="utf-8", errors="ignore")[:8000]}
    return {"ok": True, "count": len(matches), "items": matches[:25]}


class AgyBridgeHandler:
    QUOTA_RE = re.compile(
        r"^(?P<group>.+?)(?:\t+|\s{2,})(?P<window>(?:Weekly|Five Hour|5h|7d|Daily).*?Limit\s*Remaining)(?:\t+|\s{2,})(?P<pct>\d+(?:\.\d+)?)%(?:\t+|\s{2,})(?P<reset>.+)$",
        re.IGNORECASE,
    )
    ANSI_RE = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]|\r")
    DEFAULT_MODELS: list[dict[str, str]] = [
        {"id": "gemini-4-hydrogen-xhigh", "name": "Gemini Hydrogen (XHigh)", "effort": "xhigh", "family": "hydrogen"},
        {"id": "gemini-4-hydrogen-high", "name": "Gemini Hydrogen (High)", "effort": "high", "family": "hydrogen"},
        {"id": "gemini-4-hydrogen-medium", "name": "Gemini Hydrogen (Medium)", "effort": "medium", "family": "hydrogen"},
        {"id": "gemini-4-hydrogen-low", "name": "Gemini Hydrogen (Low)", "effort": "low", "family": "hydrogen"},
        {"id": "gemini-helium-xhigh", "name": "Gemini Helium (XHigh)", "effort": "xhigh", "family": "helium"},
        {"id": "gemini-helium-high", "name": "Gemini Helium (High)", "effort": "high", "family": "helium"},
        {"id": "gemini-helium-medium", "name": "Gemini Helium (Medium)", "effort": "medium", "family": "helium"},
        {"id": "gemini-helium-low", "name": "Gemini Helium (Low)", "effort": "low", "family": "helium"},
    ]

    def __init__(self) -> None:
        self.home = Path.home()
        self.profiles_dir = self.home / ".jarvis-agy-profiles"
        self.accounts_file = self.profiles_dir / "accounts.json"
        self.token_file = self.home / ".gemini" / "jetski-standalone-oauth-token"
        self.antigem_accts_dir = self.home / ".gemini" / "antigem-accounts"
        self.lock = threading.Lock()
        self._cache: dict[str, Any] = {"fetched_at": 0.0, "email": "", "version": "", "models": [], "usage": {}}
        self._refreshing: bool = False
        self._login_proc: Any = None
        self._login_tmp: str = ""
        self._login_state: dict[str, Any] = {"pending": False, "done": False, "ok": False, "error": "", "email": ""}
        self._jobs: dict[str, dict[str, Any]] = {}
        self.jobs_dir = self.profiles_dir / "jobs"
        try:
            cf = self.profiles_dir / "status_cache.json"
            if cf.is_file():
                d = json.loads(cf.read_text(encoding="utf-8"))
                if isinstance(d, dict):
                    self._cache.update(d)
        except Exception:
            pass

    @staticmethod
    def _is_pid_alive(pid: int) -> bool:
        if pid <= 0:
            return False
        try:
            os.kill(pid, 0)
            return True
        except Exception:
            return False

    def _persist_job(self, jid: str) -> None:
        job = self._jobs.get(jid)
        if not job:
            return
        try:
            self.jobs_dir.mkdir(parents=True, exist_ok=True)
            cond = job.get("_cond")
            if cond is not None:
                with cond:
                    snap = {
                        "id": jid,
                        "model": job.get("model", ""),
                        "pid": int(job.get("pid") or 0),
                        "done": bool(job.get("done")),
                        "stopped": bool(job.get("stopped")),
                        "events": list(job.get("events") or [])[-180:],
                        "result": job.get("result"),
                        "updated_at": time.time(),
                    }
            else:
                snap = {
                    "id": jid,
                    "model": job.get("model", ""),
                    "pid": int(job.get("pid") or 0),
                    "done": bool(job.get("done")),
                    "stopped": bool(job.get("stopped")),
                    "events": list(job.get("events") or [])[-180:],
                    "result": job.get("result"),
                    "updated_at": time.time(),
                }
            jf = self.jobs_dir / f"{jid}.json"
            tmp = self.jobs_dir / f"{jid}.tmp"
            tmp.write_text(json.dumps(snap, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp, jf)
            # Prune old finished jobs (> 40 files)
            all_jf = sorted(self.jobs_dir.glob("agy-*.json"), key=lambda p: p.stat().st_mtime, reverse=True)
            now_ts = time.time()
            for idx, old_f in enumerate(all_jf):
                try:
                    if idx >= 40:
                        old_f.unlink()
                        continue
                    # Sweep orphaned pre-spawn job files stuck at pid=0, done=false older than 180s
                    if idx > 0 and old_f.stat().st_size < 320 and (now_ts - old_f.stat().st_mtime) > 180:
                        jd = json.loads(old_f.read_text(encoding="utf-8", errors="ignore"))
                        if isinstance(jd, dict) and not jd.get("done") and int(jd.get("pid") or 0) == 0:
                            old_f.unlink()
                except Exception:
                    pass
        except Exception:
            pass

    def _load_job_disk(self, jid: str) -> dict[str, Any] | None:
        safe_id = re.sub(r"[^a-zA-Z0-9_-]", "", jid or "")
        if not safe_id:
            return None
        jf = self.jobs_dir / f"{safe_id}.json"
        if not jf.is_file():
            return None
        try:
            d = json.loads(jf.read_text(encoding="utf-8"))
            return d if isinstance(d, dict) else None
        except Exception:
            return None

    def _candidate_token_files(self) -> list[Path]:
        cli_dir = self.token_file.parent / "antigravity-cli"
        return [
            cli_dir / "antigravity-oauth-token-unified",
            cli_dir / "antigravity-oauth-token",
            self.token_file,
        ]

    def _read_tok(self) -> dict[str, Any]:
        for tf in self._candidate_token_files():
            try:
                if tf.is_file() and tf.stat().st_size > 2:
                    d = json.loads(tf.read_text(encoding="utf-8", errors="ignore"))
                    if isinstance(d, dict) and d:
                        return d
            except Exception:
                continue
        return {}

    def active_email(self) -> str:
        for tf in self._candidate_token_files():
            try:
                if not tf.is_file() or tf.stat().st_size <= 2:
                    continue
                d = json.loads(tf.read_text(encoding="utf-8", errors="ignore"))
                if isinstance(d, dict):
                    em = str(d.get("id_token_email") or d.get("email") or d.get("account_email") or "").strip()
                    if em:
                        return em
            except Exception:
                continue
        return str(self._cache.get("email") or "").strip()

    def is_signed_in(self) -> bool:
        for tf in self._candidate_token_files():
            try:
                if not tf.is_file() or tf.stat().st_size <= 2:
                    continue
                t = json.loads(tf.read_text(encoding="utf-8", errors="ignore"))
                if not isinstance(t, dict):
                    continue
                inner = t.get("token") if isinstance(t.get("token"), dict) else {}
                if inner.get("refresh_token") or inner.get("access_token") or t.get("id_token_email") or t.get("email"):
                    return True
            except Exception:
                continue
        u = self._cache.get("usage") if isinstance(self._cache.get("usage"), dict) else {}
        return bool(u.get("quotas") or u.get("five_hour_left") is not None)

    def active_tier(self) -> str:
        tok = self._read_tok()
        tier = str(tok.get("tier_display_name") or tok.get("tier") or "").strip()
        if tier:
            return tier
        return "Google AI Pro" if self.active_email() else ""

    def list_accounts(self) -> list[dict[str, Any]]:
        cur = self.active_email().lower()
        merged: dict[str, dict[str, Any]] = {}
        try:
            if self.accounts_file.is_file():
                st = json.loads(self.accounts_file.read_text(encoding="utf-8"))
                for a in st.get("accounts", []):
                    em = str(a.get("email") or "").strip()
                    if em:
                        merged[em.lower()] = {**a, "active": em.lower() == cur and bool(cur)}
        except Exception:
            pass
        if self.antigem_accts_dir.is_dir():
            for fp in sorted(self.antigem_accts_dir.glob("*.json")):
                try:
                    raw = json.loads(fp.read_text(encoding="utf-8", errors="ignore"))
                    em = str(raw.get("email") or fp.stem).strip()
                    if em and em.lower() not in merged:
                        merged[em.lower()] = {"id": em.lower(), "email": em, "name": str(raw.get("name") or em.split("@")[0]), "source": "discovered", "active": em.lower() == cur and bool(cur)}
                except Exception:
                    continue
        if cur and cur not in merged:
            merged[cur] = {"id": cur, "email": self.active_email(), "name": self.active_email().split("@")[0], "source": "active_token", "active": True}
        return sorted(merged.values(), key=lambda x: (not x.get("active"), x.get("email", "")))

    def snapshot_account(self, label: str = "") -> dict[str, Any]:
        tok = self._read_tok()
        if not tok:
            return {"ok": False, "error": "No active Antigravity token to snapshot"}
        em = (label or self.active_email() or f"account_{int(time.time())}").strip()
        aid = re.sub(r"[^a-z0-9@._-]+", "_", em.lower())
        pdir = self.profiles_dir / aid
        pdir.mkdir(parents=True, exist_ok=True)
        (pdir / "jetski_token.json").write_text(json.dumps(tok, indent=2), encoding="utf-8")
        try:
            st = json.loads(self.accounts_file.read_text(encoding="utf-8")) if self.accounts_file.is_file() else {"accounts": []}
        except Exception:
            st = {"accounts": []}
        if not any(str(a.get("email", "")).lower() == em.lower() for a in st["accounts"]):
            st["accounts"].append({"id": aid, "email": em, "name": em.split("@")[0], "source": "jarvis"})
        self.profiles_dir.mkdir(parents=True, exist_ok=True)
        self.accounts_file.write_text(json.dumps(st, indent=2), encoding="utf-8")
        return {"ok": True, "email": em, "accounts": self.list_accounts()}

    def switch_account(self, q: str) -> dict[str, Any]:
        ql = (q or "").strip().lower()
        payload = None
        cand = self.profiles_dir / re.sub(r"[^a-z0-9@._-]+", "_", ql) / "jetski_token.json"
        if cand.is_file():
            payload = json.loads(cand.read_text(encoding="utf-8"))
        elif self.antigem_accts_dir.is_dir():
            for fp in self.antigem_accts_dir.glob("*.json"):
                try:
                    raw = json.loads(fp.read_text(encoding="utf-8"))
                    if str(raw.get("email") or fp.stem).strip().lower() == ql and isinstance(raw.get("token"), dict):
                        cur = self._read_tok()
                        payload = dict(raw["token"])
                        if cur.get("writer_id") and not payload.get("writer_id"):
                            payload["writer_id"] = cur["writer_id"]
                        break
                except Exception:
                    continue
        if payload is None:
            return {"ok": False, "error": f"Account not found: {q}"}
        if self.is_signed_in():
            self.snapshot_account()
        for target_tf in self._candidate_token_files():
            if target_tf == self.token_file or target_tf.exists():
                target_tf.parent.mkdir(parents=True, exist_ok=True)
                target_tf.write_text(json.dumps(payload, indent=2), encoding="utf-8")
                try:
                    os.chmod(target_tf, 0o600)
                except Exception:
                    pass
        self._cache["fetched_at"] = 0.0
        st = self.get_status(force_refresh=True)
        return {"ok": True, "email": st.get("email", ""), "status": st}

    def delete_account(self, q: str) -> dict[str, Any]:
        ql = (q or "").strip().lower()
        try:
            st = json.loads(self.accounts_file.read_text(encoding="utf-8")) if self.accounts_file.is_file() else {"accounts": []}
            st["accounts"] = [a for a in st.get("accounts", []) if str(a.get("email", "")).lower() != ql]
            self.accounts_file.write_text(json.dumps(st, indent=2), encoding="utf-8")
        except Exception:
            pass
        shutil.rmtree(self.profiles_dir / re.sub(r"[^a-z0-9@._-]+", "_", ql), ignore_errors=True)
        return {"ok": True, "accounts": self.list_accounts()}

    def _refresh_status_worker(self, agy: str, target_email: str) -> None:
        try:
            ver_h = [""]
            mod_h: list[list[dict[str, str]]] = [[]]
            use_h: list[dict[str, Any]] = [{}]

            def _v() -> None:
                try:
                    p = subprocess.run([agy, "--version"], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=6)
                    ver_h[0] = next((l for l in (p.stdout + "\n" + p.stderr).splitlines() if l.strip() and "server_zerog" not in l and "ERROR:" not in l), "").strip()
                except Exception:
                    pass

            def _m() -> None:
                mods: list[dict[str, str]] = []
                try:
                    pm = subprocess.run([agy, "models"], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=32)
                    for l in (pm.stdout + "\n" + pm.stderr).splitlines():
                        cl = self.ANSI_RE.sub("", l).strip()
                        m = re.match(r"^(gemini-[a-z0-9._-]+)\s+(.+)$", cl, re.I)
                        if m:
                            mid = m.group(1).strip()
                            mods.append({"id": mid, "name": m.group(2).strip(), "effort": mid.split("-")[-1]})
                except Exception:
                    pass
                mod_h[0] = mods

            def _u() -> None:
                quotas: list[dict[str, Any]] = []
                u_lines: list[str] = []
                f_left, s_left, f_rst, s_rst = None, None, "", ""
                try:
                    pu = subprocess.run([agy, "usage"], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=32)
                    for l in (pu.stdout + "\n" + pu.stderr).splitlines():
                        cl = self.ANSI_RE.sub("", l).strip()
                        if not cl or cl.startswith(("ERROR:", "Fetching")) or "server_zerog" in cl:
                            continue
                        u_lines.append(cl)
                        qm = self.QUOTA_RE.match(cl)
                        if qm:
                            grp, win, pct, rst = qm.group("group").strip(), qm.group("window").strip(), float(qm.group("pct")), qm.group("reset").strip()
                            kind = "five_hour" if ("five" in win.lower() or "5h" in win.lower()) else ("seven_day" if ("week" in win.lower() or "7d" in win.lower()) else "other")
                            quotas.append({"group": grp, "window": win, "kind": kind, "percent_left": pct, "resets_at": rst})
                            if kind == "five_hour" and (f_left is None or grp.lower().startswith("gemini")):
                                f_left, f_rst = pct, rst
                            elif kind == "seven_day" and (s_left is None or grp.lower().startswith("gemini")):
                                s_left, s_rst = pct, rst
                except Exception:
                    pass
                use_h[0] = {"quotas": quotas, "five_hour_left": f_left, "five_hour_reset": f_rst, "seven_day_left": s_left, "seven_day_reset": s_rst, "usage_raw": "\n".join(u_lines)}

            ts = [threading.Thread(target=fn, daemon=True) for fn in (_v, _m, _u)]
            for t in ts:
                t.start()
            for t in ts:
                t.join(timeout=34)

            with self.lock:
                mods = mod_h[0] if mod_h[0] else list(self._cache.get("models") or self.DEFAULT_MODELS)
                usage = use_h[0] if (use_h[0].get("quotas") or use_h[0].get("five_hour_left") is not None) else dict(self._cache.get("usage") or {})
                self._cache = {
                    "fetched_at": time.time(),
                    "email": target_email,
                    "version": ver_h[0] or self._cache.get("version", ""),
                    "models": mods,
                    "usage": usage,
                }
            try:
                self.profiles_dir.mkdir(parents=True, exist_ok=True)
                (self.profiles_dir / "status_cache.json").write_text(json.dumps(self._cache, indent=2), encoding="utf-8")
            except Exception:
                pass
        finally:
            with self.lock:
                self._refreshing = False

    def get_status(self, force_refresh: bool = False) -> dict[str, Any]:
        agy = _find_bin("agy")
        signed = self.is_signed_in()
        email = self.active_email()
        now = time.time()
        with self.lock:
            email_changed = bool(email and self._cache.get("email") and self._cache.get("email") != email)
            if email_changed:
                self._cache["fetched_at"] = 0.0
                self._cache["usage"] = {}
            stale = (now - float(self._cache.get("fetched_at") or 0.0) > 90.0) or not (self._cache.get("usage") or {}).get("quotas")
            should_refresh = bool(agy and signed and (force_refresh or stale or email_changed) and not self._refreshing)
            if should_refresh:
                self._refreshing = True
            refreshing = bool(self._refreshing)
            ver = str(self._cache.get("version") or ("1.6.1" if agy else ""))
            models = list(self._cache.get("models") or (self.DEFAULT_MODELS if (agy and signed) else []))
            u = dict(self._cache.get("usage") or {})
        if should_refresh and agy:
            threading.Thread(target=self._refresh_status_worker, args=(agy, email), daemon=True).start()
        return {
            "ok": True,
            "installed": bool(agy),
            "agy_bin": agy,
            "agy_version": ver,
            "version": ver,
            "connected": bool(agy and signed),
            "refreshing": refreshing,
            "email": email,
            "tier": self.active_tier() if signed else "",
            "models": models,
            "quotas": u.get("quotas", []),
            "five_hour_left": u.get("five_hour_left"),
            "five_hour_reset": u.get("five_hour_reset", ""),
            "seven_day_left": u.get("seven_day_left"),
            "seven_day_reset": u.get("seven_day_reset", ""),
            "usage_raw": u.get("usage_raw", ""),
            "accounts": self.list_accounts(),
        }

    def _cleanup_login_proc(self) -> None:
        if self._login_proc is not None:
            try:
                if self._login_proc.stdout:
                    self._login_proc.stdout.close()
            except Exception:
                pass
            try:
                if self._login_proc.stdin:
                    self._login_proc.stdin.close()
            except Exception:
                pass
            try:
                if self._login_proc.poll() is None:
                    self._login_proc.terminate()
            except Exception:
                pass
            self._login_proc = None
        if self._login_tmp:
            shutil.rmtree(self._login_tmp, ignore_errors=True)
            self._login_tmp = ""

    def get_login_status(self) -> dict[str, Any]:
        with self.lock:
            st = dict(self._login_state)
        st["connected"] = self.is_signed_in()
        if not st.get("email") and st["connected"]:
            st["email"] = self.active_email()
        return st

    def start_login(self, add_account: bool = False) -> dict[str, Any]:
        agy = _find_bin("agy")
        if not agy:
            return {"ok": False, "error": "agy CLI not installed"}
        if self.is_signed_in():
            self.snapshot_account()
            if not add_account:
                return {"ok": True, "already_connected": True, "email": self.active_email()}
        self._cleanup_login_proc()
        prev_tok = json.dumps(self._read_tok(), sort_keys=True)
        import tempfile
        tmp_dir = tempfile.mkdtemp(prefix="jarvis_agy_login_")
        self._login_tmp = tmp_dir
        sh_bin = "/system/bin/sh" if os.path.exists("/system/bin/sh") else "/bin/sh"
        for tool_name in ("termux-open-url", "xdg-open", "am"):
            p = Path(tmp_dir) / tool_name
            p.write_text(f"#!{sh_bin}\nexit 0\n", encoding="utf-8")
            os.chmod(p, 0o755)
        env = dict(os.environ)
        env["PATH"] = f"{tmp_dir}:{env.get('PATH', '')}"
        proc = subprocess.Popen(
            [agy, "login"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            env=env, text=True, bufsize=1,
        )
        self._login_proc = proc
        with self.lock:
            self._login_state = {"pending": True, "done": False, "ok": False, "error": "", "email": ""}
        buf: list[str] = []
        url_holder = [""]
        ev_ready = threading.Event()

        def _watch() -> None:
            sent_enter = False
            try:
                assert proc.stdout is not None
                for ln in proc.stdout:
                    cl = self.ANSI_RE.sub("", ln)
                    buf.append(cl)
                    if not sent_enter and proc.stdin and ("Google OAuth" in cl or "Select login method" in cl):
                        sent_enter = True
                        try:
                            proc.stdin.write("\n")
                            proc.stdin.flush()
                        except Exception:
                            pass
                    unwrapped = re.sub(r"\r?\n[ ]*", "", "".join(buf))
                    m = re.search(r"https://accounts\.google\.com/o/oauth2/auth[^\s\"'<>]+", unwrapped)
                    if m and not url_holder[0]:
                        url_holder[0] = m.group(0)
                        ev_ready.set()
                rc = proc.wait()
                new_tok = json.dumps(self._read_tok(), sort_keys=True)
                ok_done = rc == 0 or (self.is_signed_in() and new_tok != prev_tok)
                if ok_done:
                    self.snapshot_account()
                    with self.lock:
                        self._cache["fetched_at"] = 0.0
                with self.lock:
                    self._login_state = {
                        "pending": False, "done": True, "ok": bool(ok_done),
                        "email": self.active_email() if ok_done else "",
                        "error": "" if ok_done else "Sign-in cancelled",
                    }
            except Exception as ex:
                with self.lock:
                    self._login_state = {"pending": False, "done": True, "ok": False, "email": "", "error": str(ex)}
            finally:
                ev_ready.set()
                try:
                    if proc.stdout:
                        proc.stdout.close()
                    if proc.stdin:
                        proc.stdin.close()
                except Exception:
                    pass
                shutil.rmtree(tmp_dir, ignore_errors=True)
                if self._login_tmp == tmp_dir:
                    self._login_tmp = ""

        threading.Thread(target=_watch, daemon=True).start()
        ev_ready.wait(timeout=14.0)
        if url_holder[0]:
            return {"ok": True, "already_connected": False, "mode": "loopback_auto", "login_url": url_holder[0]}
        self._cleanup_login_proc()
        return {"ok": False, "error": "Could not capture OAuth URL from `agy login`"}

    def submit_login_code(self, raw_code: str) -> dict[str, Any]:
        raw = (raw_code or "").strip()
        if raw.startswith(("http://localhost:", "http://127.0.0.1:")):
            try:
                with urllib.request.urlopen(raw, timeout=8) as r:
                    _ = r.read()
                for _ in range(12):
                    time.sleep(0.25)
                    st = self.get_login_status()
                    if st.get("done") and st.get("ok"):
                        return {"ok": True, "connected": True, "email": st.get("email", ""), "status": self.get_status(force_refresh=True)}
                return {"ok": True, "connected": self.is_signed_in(), "email": self.active_email()}
            except Exception as exc:
                return {"ok": False, "error": f"Callback error: {exc}"}
        m = re.search(r"[?&]code=([^&\s\"'<>]+)", raw)
        code = urllib.parse.unquote(m.group(1)) if m else raw
        if not code or self._login_proc is None or self._login_proc.stdin is None:
            return {"ok": False, "error": "Chrome me 'Continue to Google Antigravity' tap karte hi login automatic complete ho jata hai."}
        try:
            self._login_proc.stdin.write(code + "\n")
            self._login_proc.stdin.flush()
        except Exception as exc:
            return {"ok": False, "error": str(exc)}
        for _ in range(14):
            time.sleep(0.4)
            st = self.get_login_status()
            if st.get("done") and st.get("ok"):
                return {"ok": True, "connected": True, "email": st.get("email", ""), "status": self.get_status(force_refresh=True)}
        return {"ok": False, "error": "Submitted; tap Refresh Status."}

    def start_job(self, prompt: str, cwd: str = "", model: str = "", effort: str = "", conversation_id: str = "") -> dict[str, Any]:
        agy = _find_bin("agy")
        if not agy or not self.is_signed_in():
            return {"ok": False, "error": "Antigravity CLI not signed in"}
        mod = (model or "gemini-4-hydrogen-xhigh").strip()
        if mod in ("auto", "default"):
            mod = "gemini-4-hydrogen-xhigh"
        cmd = [agy, "--no-server", "-p", prompt, "--output-format", "stream-json", "--mode", "accept-edits", "--dangerously-skip-permissions", "--model", mod]
        has_model_tier = any(mod.lower().endswith(sfx) for sfx in ("-xhigh", "-high", "-medium", "-low", "-max"))
        if not has_model_tier and effort in ("low", "medium", "high", "xhigh", "max"):
            cmd.extend(["--effort", effort])
        if conversation_id:
            cmd.extend(["--conversation", conversation_id])
        jid = "agy-" + uuid.uuid4().hex[:10]
        self._jobs[jid] = {"events": [], "done": False, "stopped": False, "pid": 0, "proc": None, "result": None, "model": mod, "_cond": threading.Condition()}
        self._persist_job(jid)
        if len(self._jobs) > 24:
            for old_k in list(self._jobs.keys())[:-12]:
                if self._jobs[old_k].get("done"):
                    self._jobs.pop(old_k, None)

        def _worker() -> None:
            job = self._jobs[jid]
            def push_ev(ev: dict[str, Any]) -> None:
                with job["_cond"]:
                    job["events"].append(ev)
                    ev_cnt = len(job["events"])
                    job["_cond"].notify_all()
                if ev.get("type") in ("thinking", "tool_done", "notice") or ev_cnt % 6 == 0:
                    self._persist_job(jid)

            def is_stale_conv_err(txt: str) -> bool:
                low = (txt or "").lower()
                return "conversation" in low and any(w in low for w in ("not found", "does not exist", "unknown", "invalid", "expired"))

            def strip_conv_flag(raw_cmd: list[str]) -> tuple[list[str], bool]:
                out_c: list[str] = []
                removed = False
                i = 0
                while i < len(raw_cmd):
                    if raw_cmd[i] == "--conversation" and i + 1 < len(raw_cmd):
                        removed = True
                        i += 2
                        continue
                    out_c.append(raw_cmd[i])
                    i += 1
                return out_c, removed

            def exec_once(run_cmd: list[str]) -> dict[str, Any]:
                proc = subprocess.Popen(run_cmd, cwd=cwd if os.path.isdir(cwd) else str(self.home), stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1)
                job["proc"] = proc
                job["pid"] = proc.pid
                self._persist_job(jid)
                agg, thoughts, steps, edited_files, cid, fres = [], [], [], [], conversation_id, {}

                def rec_step(tn: str, ta: dict[str, Any], pv: str, ok_step: bool = True) -> None:
                    rec = {"tool": tn, "ok": ok_step, "args": ta, "output": pv[:2400], "preview": pv[:420]}
                    steps.append(rec)
                    if tn in ("write_file", "edit_file", "multi_edit", "write_to_file", "replace_file_content", "multi_replace_file_content"):
                        fp = str(ta.get("path") or ta.get("TargetFile") or ta.get("target_file") or ta.get("absolute_file_path") or "").strip()
                        if fp and fp not in edited_files:
                            edited_files.append(fp)
                    push_ev({"type": "tool_done", "step": len(steps), **rec})

                assert proc.stdout is not None
                for ln in proc.stdout:
                    if job["stopped"]:
                        break
                    s = ln.strip()
                    if not s or "server_zerog" in s:
                        continue
                    try:
                        obj = json.loads(s)
                    except Exception:
                        continue
                    ev = obj.get("event") or obj.get("type") or ""
                    if ev == "init":
                        cid = str(obj.get("conversation_id") or (obj.get("init") or {}).get("conversation_id") or cid)
                        push_ev({"type": "thinking", "step": 1, "model": mod, "conversation_id": cid})
                    elif ev == "step_update" and isinstance(obj.get("step_update"), dict):
                        su = obj["step_update"]
                        st = str(su.get("step_type") or "").lower()
                        dt = str(su.get("text_delta") or "")
                        pr = su.get("planner_response") if isinstance(su.get("planner_response"), dict) else None
                        if pr:
                            pr_th, pr_tx = str(pr.get("thought") or ""), str(pr.get("response") or pr.get("modified_response") or "")
                            if pr_th:
                                thoughts.append(pr_th)
                                push_ev({"type": "thought", "step": len(steps) + 1, "text": pr_th[:360]})
                            if pr_tx and not agg:
                                agg.append(pr_tx)
                                push_ev({"type": "delta", "text": pr_tx})
                        if "think" in st or "thought" in st or su.get("thinking") or su.get("thought"):
                            th_t = dt or str(su.get("thought") or su.get("thinking") or "")
                            if th_t:
                                thoughts.append(th_t)
                                push_ev({"type": "thought", "step": len(steps) + 1, "text": th_t[:360]})
                        elif st in ("agent_response", "planner_response", "response") and dt:
                            agg.append(dt)
                            push_ev({"type": "delta", "text": dt})
                        else:
                            nk = next((k for k in ("run_command", "view_file", "write_to_file", "replace_file_content", "list_dir", "grep_search", "find_by_name") if isinstance(su.get(k), dict)), "")
                            if st == "tool_call" or su.get("tool_name") or su.get("tool_call") or nk or st in ("run_command", "view_file", "write_to_file", "file_edit", "file_view", "list_dir", "grep_search", "find_by_name", "tool_result"):
                                tn = str(su.get("tool_name") or (su.get("tool_call") or {}).get("name") or nk or su.get("name") or st or "tool")
                                raw_ta = su.get("arguments") or (su.get("tool_call") or {}).get("arguments") or (su.get(nk) if nk else None) or {}
                                if isinstance(raw_ta, str):
                                    try:
                                        raw_ta = json.loads(raw_ta)
                                    except Exception:
                                        raw_ta = {"raw": raw_ta}
                                ta = raw_ta if isinstance(raw_ta, dict) else {}
                                if tn in ("view_file", "file_view"):
                                    tn = "read_file"
                                elif tn == "write_to_file":
                                    tn = "write_file"
                                elif tn in ("replace_file_content", "multi_replace_file_content", "file_edit"):
                                    tn = "edit_file"
                                elif tn == "list_dir":
                                    tn = "list_files"
                                sv = str(su.get("state") or su.get("status") or "").upper()
                                tr_o = su.get("tool_result") if isinstance(su.get("tool_result"), dict) else None
                                if sv in ("DONE", "COMPLETED", "SUCCESS", "ERROR") or tr_o is not None:
                                    pv = str((tr_o.get("output") if tr_o else None) or su.get("output") or su.get("result") or dt or json.dumps(ta, ensure_ascii=False))
                                    rec_step(tn, ta, pv, ok_step=not bool(su.get("tool_result_is_error")) and sv != "ERROR")
                                else:
                                    push_ev({"type": "tool_start", "step": len(steps) + 1, "tool": tn, "args": ta})
                    elif ev in ("text_delta", "delta") and obj.get("text"):
                        agg.append(str(obj["text"]))
                        push_ev({"type": "delta", "text": str(obj["text"])})
                    elif ev == "result" and isinstance(obj.get("result"), dict):
                        fres = obj["result"]
                err_t = proc.stderr.read().strip() if proc.stderr else ""
                if proc.stderr:
                    proc.stderr.close()
                if proc.stdout:
                    proc.stdout.close()
                rc = proc.wait()
                u = fres.get("usage") if isinstance(fres.get("usage"), dict) else {}
                resp_raw = str(fres.get("response") or "".join(agg)).strip()
                resp_clean = re.sub(r"<think(?:ing|ought)?>[\s\S]*?(?:</think(?:ing|ought)?>|$)", "", resp_raw, flags=re.I).strip()
                err_final = str(fres.get("error") or err_t or "")
                return {
                    "ok": fres.get("status") != "ERROR" and (rc == 0 or bool(resp_clean)),
                    "content": resp_clean,
                    "thought_text": "".join(thoughts).strip()[:3000],
                    "thought_ms": int(float(fres.get("duration_seconds") or 0) * 1000),
                    "tokens_in": int(u.get("input_tokens") or u.get("prompt_tokens") or 0),
                    "tokens_out": int(u.get("output_tokens") or u.get("completion_tokens") or 0),
                    "steps": steps,
                    "edited_files": edited_files,
                    "conversation_id": str(fres.get("conversation_id") or cid),
                    "model": mod,
                    "error": err_final,
                }

            try:
                _power_acquire(f"agy:{jid}")
                res = exec_once(cmd)
                if not job["stopped"] and not res.get("ok") and is_stale_conv_err(f"{res.get('error', '')} {res.get('content', '')}"):
                    retry_cmd, removed = strip_conv_flag(cmd)
                    if removed:
                        with job["_cond"]:
                            job["events"].append({"type": "notice", "text": "Previous remote session expired — continuing fresh on Antigravity..."})
                            job["_cond"].notify_all()
                        res = exec_once(retry_cmd)
                job["result"] = res
            except Exception as ex:
                job["result"] = {"ok": False, "error": str(ex), "content": "", "steps": []}
            finally:
                with job["_cond"]:
                    job["done"] = True
                    job["proc"] = None
                    job["pid"] = 0
                    job["_cond"].notify_all()
                self._persist_job(jid)
                _power_release(f"agy:{jid}")

        threading.Thread(target=_worker, daemon=True).start()
        return {"ok": True, "job_id": jid, "model": mod}

    def get_job(self, jid: str, since: int = 0, wait_ms: int = 0) -> dict[str, Any]:
        job = self._jobs.get(jid)
        if not job:
            disk = self._load_job_disk(jid)
            if not disk:
                return {"ok": False, "error": "Unknown agy job_id"}
            evs_d = list(disk.get("events") or [])[since:]
            done_d = bool(disk.get("done"))
            res_d = disk.get("result")
            if not done_d and not self._is_pid_alive(int(disk.get("pid") or 0)):
                done_d = True
                res_d = {"ok": False, "content": "", "error": "Bridge restarted while Antigravity job was running", "model": disk.get("model", "")}
            out_d: dict[str, Any] = {
                "ok": True,
                "events": evs_d,
                "next_since": since + len(evs_d),
                "next_cursor": since + len(evs_d),
                "done": done_d,
                "result": res_d,
            }
            if done_d and isinstance(res_d, dict):
                out_d.update({
                    "job_ok": bool(res_d.get("ok")),
                    "final_text": str(res_d.get("content") or ""),
                    "error": str(res_d.get("error") or ""),
                    "model": str(res_d.get("model") or ""),
                    "tokens_in": int(res_d.get("tokens_in") or 0),
                    "tokens_out": int(res_d.get("tokens_out") or 0),
                    "conversation_id": str(res_d.get("conversation_id") or ""),
                    "edited_files": list(res_d.get("edited_files") or []),
                    "thought_text": str(res_d.get("thought_text") or ""),
                })
            return out_d
        cond = job.get("_cond")
        if wait_ms > 0 and cond is not None:
            deadline = time.monotonic() + min(wait_ms, 8000) / 1000.0
            with cond:
                while len(job["events"]) <= since and not job["done"]:
                    rem = deadline - time.monotonic()
                    if rem <= 0:
                        break
                    cond.wait(timeout=rem)
        if cond is not None:
            with cond:
                evs = list(job["events"][since:])
                done = bool(job["done"])
                next_idx = since + len(evs)
        else:
            evs = list(job["events"][since:])
            done = bool(job["done"])
            next_idx = since + len(evs)
        res = job["result"] if done else None
        out: dict[str, Any] = {
            "ok": True,
            "events": evs,
            "next_since": next_idx,
            "next_cursor": next_idx,
            "done": done,
            "result": res,
        }
        if done and isinstance(res, dict):
            out.update({
                "job_ok": bool(res.get("ok")),
                "final_text": str(res.get("content") or ""),
                "error": str(res.get("error") or ""),
                "model": str(res.get("model") or ""),
                "tokens_in": int(res.get("tokens_in") or 0),
                "tokens_out": int(res.get("tokens_out") or 0),
                "conversation_id": str(res.get("conversation_id") or ""),
                "edited_files": list(res.get("edited_files") or []),
                "thought_text": str(res.get("thought_text") or ""),
            })
        return out

    def stop_job(self, jid: str) -> dict[str, Any]:
        job = self._jobs.get(jid)
        if job:
            job["stopped"] = True
            if job.get("proc") is not None:
                try:
                    job["proc"].terminate()
                except Exception:
                    pass
        return {"ok": True}


AGY = AgyBridgeHandler()


def _antigem_iso_to_epoch(ts: str, fallback: float = 0.0) -> float:
    raw = (ts or "").strip()
    if not raw:
        return fallback
    cleaned = raw.replace(" ", "T")
    if cleaned.endswith("Z"):
        cleaned = cleaned[:-1] + "+00:00"
    cleaned = re.sub(r"\.(\d{6})\d+", r".\1", cleaned)
    try:
        return datetime.datetime.fromisoformat(cleaned).timestamp()
    except Exception:
        return fallback


def _antigem_clean_user_text(raw: str, media: list[dict[str, Any]] | None = None) -> str:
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
    notes: list[str] = []
    for item in media or []:
        if not isinstance(item, dict):
            continue
        mime = str(item.get("mime_type", ""))
        uri = str(item.get("uri", ""))
        fname = Path(uri).name if uri else ""
        if mime.startswith("image/"):
            notes.append(f"[Image: {fname}]" if fname else "[Image attached]")
        elif mime.startswith("audio/"):
            notes.append(f"[Voice note: {fname}]" if fname else "[Voice note]")
        elif mime.startswith("video/"):
            notes.append(f"[Video: {fname}]" if fname else "[Video attached]")
        elif fname:
            notes.append(f"[File: {fname}]")
    if notes:
        tag_str = " ".join(notes)
        if not cleaned or cleaned.lower() in ("voice note", "image", "audio", "video"):
            cleaned = tag_str
        else:
            cleaned = f"{cleaned}\n{tag_str}"
    return cleaned.strip()


def _find_antigem_data_dirs() -> list[Path]:
    cands = [
        Path(os.environ.get("ANTIGEM_DATA_DIR") or ""),
        Path.home() / ".gemini" / "antigravity-cli",
        Path("/data/user/0/ai.antigem/files/home/.gemini/antigravity-cli"),
        Path("/data/data/ai.antigem/files/home/.gemini/antigravity-cli"),
    ]
    out: list[Path] = []
    for p in cands:
        if str(p) and p.is_dir() and p not in out:
            out.append(p)
    return out


def list_antigem_sessions(limit: int = 30) -> list[dict[str, Any]]:
    sessions: list[dict[str, Any]] = []
    seen: set[str] = set()
    for base in _find_antigem_data_dirs():
        brain_dir = base / "brain"
        summ_db = base / "conversation_summaries.db"
        if summ_db.is_file():
            try:
                conn = sqlite3.connect(f"file:{summ_db}?mode=ro", uri=True)
                rows = conn.execute(
                    "SELECT conversation_id, title, preview, step_count, last_modified_time, workspace_uris "
                    "FROM conversation_summaries ORDER BY last_modified_time DESC LIMIT ?",
                    (max(1, min(100, limit * 2)),),
                ).fetchall()
                conn.close()
                for cid, title, preview, sc, mtime, ws_json in rows:
                    cid_s = str(cid or "").strip()
                    if not cid_s or cid_s in seen:
                        continue
                    t_path = brain_dir / cid_s / ".system_generated" / "logs" / "transcript.jsonl"
                    if not t_path.is_file():
                        continue
                    seen.add(cid_s)
                    clean_title = (title or preview or "").strip() or f"AntiGem Chat {cid_s[:8]}"
                    if len(clean_title) > 76:
                        clean_title = clean_title[:73].rstrip() + "..."
                    proj = "jarvis-core"
                    try:
                        arr = json.loads(str(ws_json or "[]"))
                        if isinstance(arr, list) and arr:
                            proj = str(arr[-1]).rstrip("/").split("/")[-1] or "jarvis-core"
                    except Exception:
                        pass
                    sessions.append({
                        "id": cid_s,
                        "thread_id": f"ag-{cid_s}",
                        "title": clean_title,
                        "project_name": proj,
                        "step_count": int(sc or 0),
                        "updated_at": _antigem_iso_to_epoch(str(mtime or "")),
                        "transcript_path": str(t_path),
                        "backend_source": "antigravity",
                    })
            except Exception:
                pass
    return sessions[:max(1, limit)]


def export_antigem_chat(chat_id: str = "", max_messages: int = 120) -> dict[str, Any]:
    sessions = list_antigem_sessions(limit=80)
    target = (chat_id or "").strip()
    chosen: dict[str, Any] | None = None
    if target:
        norm = target[3:] if target.startswith("ag-") else target
        for s in sessions:
            if s["id"] == norm or norm.lower() in s["title"].lower():
                chosen = s
                break
        if chosen is None:
            for base in _find_antigem_data_dirs():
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
                    break
    elif sessions:
        for s in sessions:
            if "movie script generation request" in s["title"].lower():
                chosen = s
                break
        if chosen is None:
            chosen = sessions[0]
    if chosen is None:
        return {"ok": False, "error": "No AntiGem transcript accessible from this Bridge"}

    t_path = Path(chosen["transcript_path"])
    messages: list[dict[str, Any]] = []
    pending_assistant: dict[str, Any] | None = None
    last_provider, last_model = "antigravity", "gemini-4-hydrogen-xhigh"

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
            ts = _antigem_iso_to_epoch(str(entry.get("created_at", "")), float(chosen.get("updated_at") or 0.0))
            if source == "USER_EXPLICIT":
                flush_assistant()
                utext = _antigem_clean_user_text(str(entry.get("content", "")), entry.get("media"))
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
                raw_m = str(entry.get("model", "") or "gemini-4-hydrogen-xhigh").strip()
                prov = "claude" if "claude" in raw_m.lower() else "antigravity"
                last_provider, last_model = prov, raw_m
                if len(body) > 20000:
                    body = body[:20000] + "\n...[truncated]"
                thought = str(entry.get("thinking", "") or "").strip()[:4000]
                pending_assistant = {
                    "id": f"ag-{chosen['id'][:8]}-a-{step_idx}",
                    "role": "assistant",
                    "content": body,
                    "thought_text": thought,
                    "provider_id": prov,
                    "model_id": raw_m,
                    "tokens_in": int(entry.get("input_tokens") or 0),
                    "tokens_out": int(entry.get("output_tokens") or 0),
                    "created_at": ts,
                }
    flush_assistant()
    total_count = len(messages)
    if max_messages > 0 and len(messages) > max_messages:
        start_idx = len(messages) - max_messages
        if start_idx > 0 and messages[start_idx].get("role") == "assistant":
            start_idx -= 1
        messages = messages[start_idx:]
    prev_ts = 0.0
    for msg in messages:
        mts = float(msg.get("created_at") or 0.0)
        if mts <= prev_ts:
            mts = prev_ts + 0.001
        msg["created_at"] = mts
        prev_ts = mts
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
            "created_at": float(messages[0]["created_at"]) if messages else float(chosen.get("updated_at") or 0.0),
            "updated_at": float(messages[-1]["created_at"]) if messages else float(chosen.get("updated_at") or 0.0),
        },
        "total_messages": total_count,
        "imported_count": len(messages),
        "messages": messages,
    }


def collect_local_device_bundle_standalone() -> dict[str, Any]:
    """Collect saved keys, Google OAuth JSONs, deploy tokens & MCPs from this device."""
    core_dir = Path.home() / "projects" / "jarvis-os" / "core"
    if (core_dir / "jarvis_os_core" / "brain_sync.py").is_file():
        try:
            import sys
            if str(core_dir) not in sys.path:
                sys.path.insert(0, str(core_dir))
            from jarvis_os_core.brain_sync import collect_local_device_bundle  # type: ignore
            from jarvis_os_core.vault import SecretVault  # type: ignore
            return collect_local_device_bundle(vault=SecretVault())
        except Exception:
            pass
    home = Path.home()
    prov_keys: dict[str, list[str]] = {}
    platforms: dict[str, str] = {}
    settings_out: dict[str, str] = {}
    oauth_tokens: dict[str, dict[str, Any]] = {}
    mcp_servers: list[dict[str, Any]] = []
    mcp_tokens: dict[str, str] = {}

    def _add_prov(pid: str, key: str) -> None:
        k = str(key or "").strip()
        if k:
            arr = prov_keys.setdefault(pid, [])
            if k not in arr:
                arr.append(k)

    def _xor_vault_load() -> dict[str, Any]:
        vpath = Path(os.environ.get("JARVIS_OS_HOME", home / ".jarvis-os")) / "vault.json"
        if not vpath.is_file():
            return {"providers": {}, "oauth": {}, "platforms": {}}
        try:
            wrapper = json.loads(vpath.read_text(encoding="utf-8"))
            if "enc" in wrapper:
                pad = hashlib.sha256(f"{os.getuid()}:{home}:jarvis-os-local-vault-v1".encode("utf-8")).digest()
                raw = base64.urlsafe_b64decode(wrapper["enc"].encode("ascii"))
                dec = bytes(b ^ pad[i % len(pad)] for i, b in enumerate(raw))
                return json.loads(dec.decode("utf-8"))
            return wrapper
        except Exception:
            return {"providers": {}, "oauth": {}, "platforms": {}}

    vd = _xor_vault_load()
    for pid, keys in (vd.get("providers") or {}).items():
        for k in (keys or []):
            _add_prov(pid, k)
    for pl, ps in (vd.get("platforms") or {}).items():
        if isinstance(ps, dict):
            tok = ps.get("token") or ps.get("api_key") or ps.get("access_key") or ""
            if tok:
                platforms[pl] = json.dumps(ps) if len(ps) > 1 else str(tok)
    if (vd.get("oauth") or {}).get("google_oauth"):
        oauth_tokens["google_oauth"] = vd["oauth"]["google_oauth"]

    # Also read jarvis-core/data/google_oauth.json & ~/.gemini/oauth_creds.json if present
    jc_gauth = home / "projects" / "jarvis-core" / "data" / "google_oauth.json"
    if jc_gauth.is_file() and "google_oauth" not in oauth_tokens:
        try:
            gf = json.loads(jc_gauth.read_text(encoding="utf-8"))
            if gf.get("accessToken") or gf.get("refreshToken"):
                oauth_tokens["google_oauth"] = {
                    "access_token": str(gf.get("accessToken") or ""),
                    "refresh_token": str(gf.get("refreshToken") or ""),
                    "client_id": str(gf.get("clientId") or ""),
                    "email": str(gf.get("email") or ""),
                    "name": str(gf.get("name") or ""),
                }
        except Exception:
            pass
    gem_oauth = home / ".gemini" / "oauth_creds.json"
    if gem_oauth.is_file() and "google_oauth" not in oauth_tokens:
        try:
            go = json.loads(gem_oauth.read_text(encoding="utf-8"))
            if go.get("access_token") or go.get("refresh_token"):
                oauth_tokens["google_oauth"] = go
        except Exception:
            pass

    for pid in ("gemini", "groq", "openrouter", "nvidia", "vansrouter", "openai", "anthropic", "huggingface"):
        kp = home / ".config" / pid / "api_key"
        if kp.is_file():
            try:
                for ln in kp.read_text(encoding="utf-8", errors="replace").splitlines():
                    _add_prov(pid, ln)
            except Exception:
                pass

    jc_set = home / "projects" / "jarvis-core" / "data" / "settings.json"
    if jc_set.is_file():
        try:
            js = json.loads(jc_set.read_text(encoding="utf-8"))
            for pid, pcfg in (js.get("providers") or {}).items():
                if isinstance(pcfg, dict) and pcfg.get("apiKey"):
                    _add_prov(str(pid), str(pcfg["apiKey"]))
            vid = js.get("video") or {}
            if isinstance(vid, dict):
                for k_src, p_dst in (
                    ("hfVideoToken", "huggingface"), ("wireflowKey", "wireflow"), ("kieKey", "kie"),
                    ("wavespeedKey", "wavespeed"), ("piapiKey", "piapi"), ("eachlabsKey", "eachlabs"),
                    ("minimaxKey", "minimax"), ("ai302Key", "302ai"), ("lumaKey", "luma"),
                    ("pexelsKey", "pexels"), ("pixabayKey", "pixabay"), ("klipyKey", "klipy"),
                    ("giphyKey", "giphy"), ("falKey", "fal"), ("replicateKey", "replicate"),
                    ("pollinationsKey", "pollinations"), ("customVideoKey", "custom_video"),
                ):
                    v_val = str(vid.get(k_src) or "").strip()
                    if v_val:
                        platforms.setdefault(p_dst, v_val)
                        if p_dst == "huggingface":
                            _add_prov("huggingface", v_val)
                            mcp_tokens.setdefault("huggingface", v_val)
                        elif p_dst in ("fal", "replicate"):
                            mcp_tokens.setdefault(p_dst, v_val)
                for sk_src, sk_dst in (
                    ("activeProvider", "video_provider"), ("hfVideoModel", "hf_video_model"),
                    ("veoModel", "veo_model"), ("wireflowWorkflowId", "wireflow_workflow_id"),
                    ("kieModel", "kie_video_model"), ("wavespeedModel", "wavespeed_video_model"),
                    ("piapiModel", "piapi_video_model"), ("eachlabsModel", "eachlabs_video_model"),
                    ("minimaxModel", "minimax_video_model"), ("lumaModel", "luma_video_model"),
                    ("customVideoUrl", "custom_video_url"), ("customVideoModel", "custom_video_model"),
                    ("falModel", "fal_video_model"), ("replicateModel", "replicate_video_model"),
                ):
                    sv = str(vid.get(sk_src) or "").strip()
                    if sv:
                        settings_out.setdefault(sk_dst, sv)
        except Exception:
            pass

    for g_mcp in (home / ".gemini" / "config" / "mcp_config.json", home / ".gemini" / "antigravity" / "mcp_config.json"):
        if g_mcp.is_file():
            try:
                gj = json.loads(g_mcp.read_text(encoding="utf-8"))
                for sid, cfg in (gj.get("mcpServers") or {}).items():
                    if not isinstance(cfg, dict):
                        continue
                    url = str(cfg.get("serverUrl") or cfg.get("url") or cfg.get("httpUrl") or "")
                    cmd = str(cfg.get("command") or "")
                    cmd_u = url or f"{cmd} {' '.join(str(x) for x in (cfg.get('args') or []))}".strip()
                    tr = "http" if url.startswith("http") else "stdio"
                    if cmd_u:
                        mcp_servers.append({"id": str(sid), "name": str(sid).replace("_", " ").title(), "transport": tr, "command_or_url": cmd_u, "auth_type": "oauth_or_token" if tr == "http" else "none", "oauth_url": url if tr == "http" else "", "enabled": True})
                    hdrs = cfg.get("headers") or {}
                    tok = str(hdrs.get("Authorization") or hdrs.get("x-api-key") or "").replace("Bearer ", "").strip()
                    if tok:
                        mcp_tokens[str(sid)] = tok
            except Exception:
                pass

    for d in (Path("/sdcard/Download"), home / "Downloads"):
        if not d.is_dir():
            continue
        for fp in sorted(d.glob("client_secret_*.json")):
            try:
                raw = json.loads(fp.read_text(encoding="utf-8"))
                sec = raw.get("installed") or raw.get("web") or {}
                if sec.get("client_id"):
                    settings_out["google_oauth_client_id"] = str(sec["client_id"])
                    if sec.get("client_secret"):
                        settings_out["google_oauth_client_secret"] = str(sec["client_secret"])
                    break
            except Exception:
                pass
        for fp in list(d.glob("google-services*.json")) + list(d.glob("jarvis-8381b-*.json")):
            try:
                jd = json.loads(fp.read_text(encoding="utf-8"))
                if jd.get("type") == "service_account" and jd.get("private_key"):
                    platforms["google_search_console"] = json.dumps(jd)
                elif "client" in jd and jd["client"]:
                    aks = jd["client"][0].get("api_key") or []
                    if aks and aks[0].get("current_key"):
                        platforms["firebase"] = str(aks[0]["current_key"])
                    for c_item in (jd.get("client") or []):
                        pkg_n = (((c_item.get("client_info") or {}).get("android_client_info") or {}).get("package_name") or "")
                        if pkg_n == "com.israil.jarvisos":
                            for oc in (c_item.get("oauth_client") or []):
                                if oc.get("client_type") == 1 and oc.get("client_id"):
                                    settings_out["google_oauth_android_client_id"] = str(oc["client_id"])
                                    settings_out["google_oauth_client_id"] = str(oc["client_id"])
                                    break
            except Exception:
                pass

    return {
        "ok": True,
        "provider_keys": prov_keys,
        "platforms": platforms,
        "settings": settings_out,
        "oauth_tokens": oauth_tokens,
        "mcp_servers": mcp_servers,
        "mcp_tokens": mcp_tokens,
    }


def prepare_mcp_oauth_standalone(
    mcp_id: str,
    server_url: str,
    redirect_uri: str = "http://127.0.0.1:48123/oauth/mcp-callback",
    auth_type: str = "mcp_oauth",
    oauth_url: str = "",
) -> dict[str, Any]:
    """Run RFC 7591 / CIMD MCP OAuth Discovery + PKCE URL construction for Android/Termux bridge."""
    import re
    core_dir = Path.home() / "projects" / "jarvis-os" / "core"
    if (core_dir / "jarvis_os_core" / "oauth.py").is_file():
        try:
            import sys
            if str(core_dir) not in sys.path:
                sys.path.insert(0, str(core_dir))
            from jarvis_os_core.oauth import prepare_mcp_oauth_pkce  # type: ignore
            return prepare_mcp_oauth_pkce(mcp_id, server_url, redirect_uri, auth_type=auth_type, oauth_url=oauth_url, force_oauth=(auth_type != "none"))
        except Exception:
            pass
    www_auth = ""
    init_ok = False
    try:
        init_body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "jarvis-os", "version": "8.4.5"}}}).encode("utf-8")
        req = urllib.request.Request(server_url, data=init_body, headers={"Content-Type": "application/json", "Accept": "application/json, text/event-stream", "User-Agent": "JarvisOS/8.4.5"}, method="POST")
        with urllib.request.urlopen(req, timeout=8) as r:
            if r.status < 300:
                init_ok = True
    except urllib.error.HTTPError as he:
        www_auth = he.headers.get("WWW-Authenticate") or ""
    except Exception:
        pass
    if init_ok and str(auth_type or "none") == "none" and not www_auth:
        return {"ok": True, "mode": "direct_open", "id": mcp_id}
    parsed = urllib.parse.urlparse(server_url)
    origin = f"{parsed.scheme}://{parsed.netloc}"
    path_part = parsed.path if parsed.path and parsed.path != "/" else ""
    prm: dict[str, Any] | None = None
    prm_urls: list[str] = []
    m_rm = re.search(r'resource_metadata="([^"]+)"', www_auth or "", re.I)
    if m_rm:
        prm_urls.append(m_rm.group(1))
    prm_urls.extend([f"{origin}/.well-known/oauth-protected-resource{path_part}", f"{origin}/.well-known/oauth-protected-resource"])
    for pu in prm_urls:
        try:
            with urllib.request.urlopen(urllib.request.Request(pu, headers={"Accept": "application/json", "User-Agent": "JarvisOS/8.4.5"}), timeout=8) as r:
                d = json.loads(r.read().decode("utf-8"))
                if isinstance(d, dict) and d.get("authorization_servers"):
                    prm = d
                    break
        except Exception:
            pass
    auth_srv = ((prm or {}).get("authorization_servers") or [origin])[0].rstrip("/")
    as_p = urllib.parse.urlparse(auth_srv)
    as_orig = f"{as_p.scheme}://{as_p.netloc}"
    as_path = as_p.path if as_p.path and as_p.path != "/" else ""
    meta: dict[str, Any] | None = None
    for cu in (
        f"{as_orig}/.well-known/oauth-authorization-server{as_path}",
        f"{as_orig}/.well-known/openid-configuration{as_path}",
        f"{auth_srv}/.well-known/oauth-authorization-server",
        f"{auth_srv}/.well-known/openid-configuration",
    ):
        try:
            with urllib.request.urlopen(urllib.request.Request(cu, headers={"Accept": "application/json", "User-Agent": "JarvisOS/8.3"}), timeout=8) as r:
                d = json.loads(r.read().decode("utf-8"))
                if isinstance(d, dict) and d.get("authorization_endpoint") and d.get("token_endpoint"):
                    meta = d
                    break
        except Exception:
            pass
    if not meta:
        return {"ok": True, "mode": "token_required", "id": mcp_id, "message": "Paste Bearer / Personal Access Token for this MCP."}
    reg_ep = meta.get("registration_endpoint") or ""
    invideo_dev = (prm or {}).get("invideo_device_authorization") if isinstance(prm, dict) else None
    fallback_cid = str((invideo_dev or {}).get("cli_client_id") or (invideo_dev or {}).get("client_id") or "")
    cid = ""
    csec = ""
    if reg_ep:
        for cname in ("Gemini CLI", "Cursor", "JarvisOS Assistant"):
            for payload in (
                {"client_name": cname, "redirect_uris": [redirect_uri], "grant_types": ["authorization_code", "refresh_token"], "response_types": ["code"], "token_endpoint_auth_method": "none"},
                {"client_name": cname, "redirect_uris": [redirect_uri], "grant_types": ["authorization_code", "refresh_token"], "response_types": ["code"]},
                {"client_name": cname, "redirect_uris": [redirect_uri], "grant_types": ["authorization_code", "refresh_token"], "response_types": ["code"], "token_endpoint_auth_method": "client_secret_post"},
            ):
                try:
                    rr = urllib.request.Request(reg_ep, data=json.dumps(payload).encode("utf-8"), headers={"Content-Type": "application/json", "Accept": "application/json", "User-Agent": "GeminiCLI/1.0"}, method="POST")
                    with urllib.request.urlopen(rr, timeout=8) as resp:
                        rj = json.loads(resp.read().decode("utf-8"))
                        cid = str(rj.get("client_id") or "")
                        csec = str(rj.get("client_secret") or "")
                        if cid:
                            break
                except Exception:
                    continue
            if cid:
                break
    if not cid and fallback_cid:
        cid = fallback_cid
    if not cid and meta.get("client_id_metadata_document_supported"):
        cid = "https://ik7800239-ui.github.io/Jarvis-app/mcp-client.json"
    if not cid:
        return {"ok": True, "mode": "token_required", "id": mcp_id, "auth_url": oauth_url or meta.get("authorization_endpoint", ""), "message": "Paste API Key / Bearer Token below."}
    ver = base64.urlsafe_b64encode(secrets.token_bytes(32)).decode("ascii").rstrip("=")
    chal = base64.urlsafe_b64encode(hashlib.sha256(ver.encode("ascii")).digest()).decode("ascii").rstrip("=")
    state = secrets.token_hex(16)
    qp: dict[str, str] = {"response_type": "code", "client_id": cid, "redirect_uri": redirect_uri, "state": state, "code_challenge": chal, "code_challenge_method": "S256"}
    m_sc = re.search(r'scope="([^"]+)"', www_auth or "", re.I)
    sc = [x for x in m_sc.group(1).split() if x] if m_sc else ((prm or {}).get("scopes_supported") or meta.get("scopes_supported") or [])
    if sc:
        qp["scope"] = " ".join(str(x) for x in sc[:40])
    res_u = (prm or {}).get("resource") or server_url
    if res_u:
        qp["resource"] = str(res_u)
    sep = "&" if "?" in meta["authorization_endpoint"] else "?"
    return {
        "ok": True,
        "mode": "browser_oauth",
        "id": mcp_id,
        "auth_url": f"{meta['authorization_endpoint']}{sep}{urllib.parse.urlencode(qp)}",
        "state": state,
        "code_verifier": ver,
        "client_id": cid,
        "client_secret": csec,
        "token_endpoint": meta["token_endpoint"],
        "redirect_uri": redirect_uri,
        "resource": str(res_u or ""),
    }


class Handler(http.server.BaseHTTPRequestHandler):
    def _send(self, code: int, payload: Any) -> None:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:  # noqa: N802
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)
        if path == "/api/health":
            env_name = _detect_bridge_env()
            self._send(200, {"ok": True, "app": "jarvis-termux-bridge", "bridge_version": "8.5.0", "env": env_name, "owner_home": str(Path.home()), "pid": os.getpid(), "home": str(Path.home()), "cwd": STATE.cwd, "active_power_tags": len(STATE.power_tags)})
            return
        if path == "/api/integrations/google":
            b = collect_local_device_bundle_standalone()
            go = (b.get("oauth_tokens") or {}).get("google_oauth") or {}
            self._send(200, {
                "ok": True,
                "connected": bool(go.get("access_token") or go.get("refresh_token")),
                "email": go.get("email", ""),
                "name": go.get("name", ""),
                "channel_name": go.get("channel_name", ""),
                "client_id": go.get("client_id", ""),
                "scope": go.get("scope", ""),
            })
            return
        if path == "/api/vault/local-sync":
            self._send(200, collect_local_device_bundle_standalone())
            return
        if path == "/api/cli/status":
            bins = {n: bool(_find_bin(n)) for n in ("python3", "pip", "pip3", "git", "node", "npm", "npx", "pkg", "apt", "ffmpeg", "ffprobe", "edge-tts", "bash", "curl", "aider", "opencode", "claude", "codex", "gemini", "agy")}
            agy_bin = _find_bin("agy")
            agy_ver = ""
            if agy_bin:
                try:
                    p = subprocess.run([agy_bin, "--version"], capture_output=True, text=True, timeout=4)
                    agy_ver = (p.stdout or p.stderr or "").strip().splitlines()[0]
                except Exception:
                    pass
            self._send(200, {"ok": True, "agy_bin": agy_bin, "agy_version": agy_ver, "bins": bins, "cwd": STATE.cwd})
            return
        if path == "/api/agy/status":
            self._send(200, AGY.get_status(force_refresh=(qs.get("refresh") or ["0"])[0] in ("1", "true", "yes")))
            return
        if path == "/api/agy/login/status":
            self._send(200, AGY.get_login_status())
            return
        if path == "/api/agy/job":
            jid = (qs.get("id") or [""])[0]
            since = int((qs.get("since") or ["0"])[0] or 0)
            wait_ms = int((qs.get("wait_ms") or ["0"])[0] or 0)
            self._send(200, AGY.get_job(jid, since=since, wait_ms=wait_ms))
            return
        if path == "/api/antigem/sessions":
            limit = int((qs.get("limit") or ["30"])[0] or 30)
            self._send(200, {"ok": True, "sessions": list_antigem_sessions(limit=limit)})
            return
        if path == "/api/antigem/import":
            cid = (qs.get("id") or [""])[0]
            limit = int((qs.get("max_messages") or qs.get("limit") or ["120"])[0] or 120)
            self._send(200, export_antigem_chat(chat_id=cid, max_messages=limit))
            return
        self._send(404, {"ok": False, "error": f"Unknown GET {path}"})

    def do_POST(self) -> None:  # noqa: N802
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        if path == "/api/social/stage_video":
            try:
                qs = urllib.parse.parse_qs(parsed.query)
                raw_name = Path((qs.get("name") or ["upload.mp4"])[0]).name
                safe_name = re.sub(r"[^a-zA-Z0-9._-]", "_", raw_name) or "upload.mp4"
                n = int(self.headers.get("Content-Length", "0") or 0)
                stage_dir = Path.home() / ".jarvis-os" / "social" / "staged"
                stage_dir.mkdir(parents=True, exist_ok=True)
                dst = stage_dir / safe_name
                data = self.rfile.read(n) if n > 0 else b""
                dst.write_bytes(data)
                self._send(200, {"ok": True, "path": str(dst), "bytes": len(data)})
            except Exception as exc:
                self._send(500, {"ok": False, "error": str(exc)})
            return
        try:
            n = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(n).decode("utf-8") or "{}") if n > 0 else {}
        except Exception as exc:
            self._send(400, {"ok": False, "error": f"Bad JSON: {exc}"})
            return

        if path == "/api/social/login_ig":
            u = str(body.get("username") or "").strip().lstrip("@")
            p = str(body.get("password") or "").strip()
            s = str(body.get("sessionid") or "").strip()
            vcode = str(body.get("verification_code") or "").strip()
            rdir = os.path.expanduser(str(body.get("repo_dir") or "~/.jarvis-tools/Instagram-CLI-python"))
            code_py = (
                "import sys, os, subprocess, importlib.util; from pathlib import Path\n"
                f"rp = {rdir!r}\n"
                "if os.path.isdir(rp) and rp not in sys.path: sys.path.insert(0, rp)\n"
                "if importlib.util.find_spec('instagrapi') is None:\n"
                "  subprocess.run([sys.executable, '-m', 'pip', 'install', '--quiet', 'instagrapi', 'pillow', 'requests'], check=False)\n"
                "from instagrapi import Client\n"
                "sd = Path.home() / '.jarvis-os' / 'social'; sd.mkdir(parents=True, exist_ok=True)\n"
                "sf = sd / 'ig_session.json'; cl = Client()\n"
                "if sf.is_file():\n"
                "  try: cl.load_settings(str(sf))\n"
                "  except Exception: pass\n"
                "u, p, s, vc = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]\n"
                "if u and p:\n"
                "  if vc: cl.login(u, p, verification_code=vc)\n"
                "  else: cl.login(u, p)\n"
                "elif s: cl.login_by_sessionid(s)\n"
                "else: cl.get_timeline_feed()\n"
                "cl.dump_settings(str(sf)); print(str(getattr(cl, 'user_id', 'ok')))\n"
            )
            py = _find_bin("python3") or "python3"
            pr = subprocess.run([py, "-c", code_py, u, p, s, vcode], capture_output=True, text=True, timeout=90)
            ok = pr.returncode == 0
            err_t = (pr.stderr or pr.stdout or "Failed").strip()[:500]
            needs_code = (not ok) and any(k in err_t.lower() for k in ("two-factor", "2fa", "challenge", "verification_code", "checkpoint", "sms", "email"))
            self._send(200, {
                "ok": ok,
                "needs_code": needs_code,
                "username": u,
                "message": (f"Instagram signed in as @{u}!" if u else "Instagram session verified") if ok else ("Enter 2FA / Email verification code from Instagram & tap Login again." if needs_code else err_t),
                "error": "" if ok else err_t,
            })
            return

        if path == "/api/integrations/google":
            home = Path.home()
            vpath = Path(os.environ.get("JARVIS_OS_HOME", home / ".jarvis-os")) / "vault.json"
            vpath.parent.mkdir(parents=True, exist_ok=True)
            pad = hashlib.sha256(f"{os.getuid()}:{home}:jarvis-os-local-vault-v1".encode("utf-8")).digest()
            vd: dict[str, Any] = {"providers": {}, "oauth": {}, "platforms": {}}
            if vpath.is_file():
                try:
                    w = json.loads(vpath.read_text(encoding="utf-8"))
                    vd = json.loads(bytes(b ^ pad[i % len(pad)] for i, b in enumerate(base64.urlsafe_b64decode(w["enc"].encode("ascii")))).decode("utf-8")) if "enc" in w else w
                except Exception:
                    pass
            tok_acc = str(body.get("accessToken") or body.get("access_token") or "").strip()
            tok_ref = str(body.get("refreshToken") or body.get("refresh_token") or "").strip()
            tok_cid = str(body.get("clientId") or body.get("client_id") or "").strip()
            prev = (vd.get("oauth") or {}).get("google_oauth") or {}
            merged = {
                **prev,
                "access_token": tok_acc or str(prev.get("access_token") or ""),
                "refresh_token": tok_ref or str(prev.get("refresh_token") or ""),
                "client_id": tok_cid or str(prev.get("client_id") or ""),
                "email": str(body.get("email") or prev.get("email") or ""),
                "name": str(body.get("name") or prev.get("name") or ""),
                "channel_name": str(body.get("channelName") or body.get("channel_name") or prev.get("channel_name") or ""),
                "scope": str(body.get("scope") or prev.get("scope") or ""),
                "obtained_at": time.time(),
            }
            vd.setdefault("oauth", {})["google_oauth"] = merged
            raw_b = json.dumps(vd, ensure_ascii=False).encode("utf-8")
            enc_s = base64.urlsafe_b64encode(bytes(b ^ pad[i % len(pad)] for i, b in enumerate(raw_b))).decode("ascii")
            vpath.write_text(json.dumps({"v": 1, "enc": enc_s}, indent=2), encoding="utf-8")
            try:
                os.chmod(vpath, 0o600)
            except OSError:
                pass
            jc_dir = home / "projects" / "jarvis-core" / "data"
            if jc_dir.is_dir():
                try:
                    gf = jc_dir / "google_oauth.json"
                    gcur = json.loads(gf.read_text(encoding="utf-8")) if gf.is_file() else {}
                    gcur.update({
                        "connected": bool(merged["access_token"] or merged["refresh_token"]),
                        "email": merged["email"],
                        "name": merged["name"],
                        "clientId": merged["client_id"],
                        "accessToken": merged["access_token"],
                        "refreshToken": merged["refresh_token"],
                        "scope": merged["scope"],
                        "updatedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                    })
                    gf.write_text(json.dumps(gcur, indent=2), encoding="utf-8")
                except Exception:
                    pass
            self._send(200, {"ok": True, "connected": bool(merged["access_token"] or merged["refresh_token"]), "email": merged["email"]})
            return

        if path == "/api/mcp/oauth/prepare":
            sid = str(body.get("id") or "").strip()
            surl = str(body.get("server_url") or "").strip()
            redir = str(body.get("redirect_uri") or "http://127.0.0.1:48123/oauth/mcp-callback").strip()
            at = str(body.get("auth_type") or "mcp_oauth").strip()
            oa = str(body.get("oauth_url") or "").strip()
            self._send(200, prepare_mcp_oauth_standalone(sid, surl, redir, auth_type=at, oauth_url=oa))
            return

        if path == "/api/social/upload_ig":
            vp = os.path.expanduser(str(body.get("video_path") or ""))
            cap = str(body.get("caption") or "")
            u = str(body.get("username") or "").strip()
            p = str(body.get("password") or "").strip()
            s = str(body.get("sessionid") or "").strip()
            rdir = os.path.expanduser(str(body.get("repo_dir") or "~/.jarvis-tools/Instagram-CLI-python"))
            code_py = (
                "import sys, os; from pathlib import Path\n"
                f"rp = {rdir!r}\n"
                "if os.path.isdir(rp) and rp not in sys.path: sys.path.insert(0, rp)\n"
                "from instagrapi import Client\n"
                "sd = Path.home() / '.jarvis-os' / 'social'; sd.mkdir(parents=True, exist_ok=True)\n"
                "sf = sd / 'ig_session.json'; cl = Client()\n"
                "if sf.is_file():\n"
                "  try: cl.load_settings(str(sf))\n"
                "  except Exception: pass\n"
                "vp, cap, u, p, s = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], sys.argv[5]\n"
                "if s: cl.login_by_sessionid(s)\n"
                "elif u and p: cl.login(u, p)\n"
                "else: cl.get_timeline_feed()\n"
                "cl.dump_settings(str(sf))\n"
                "m = cl.clip_upload(Path(vp), caption=cap)\n"
                "code = getattr(m, 'code', '') or ''\n"
                "print(f'https://www.instagram.com/reel/{code}/' if code else 'Uploaded to Instagram!')\n"
            )
            py = _find_bin("python3") or "python3"
            _power_acquire("ig_upload")
            try:
                pr = subprocess.run([py, "-c", code_py, vp, cap, u, p, s], capture_output=True, text=True, timeout=120)
            finally:
                _power_release("ig_upload")
            ok = pr.returncode == 0
            out_msg = (pr.stdout or "").strip() if ok else (pr.stderr or pr.stdout or "Upload failed").strip()[:500]
            self._send(200, {"ok": ok, "message": f"Instagram Reel uploaded: {out_msg}" if ok else out_msg})
            return

        if path == "/api/tools/run":
            res = execute_tool(str(body.get("tool", "")), body.get("args") or {})
            self._send(200, {"ok": True, "result": res})
            return

        if path == "/api/cli/check-update":
            agy_bin = _find_bin("agy")
            if not agy_bin:
                self._send(200, {"ok": False, "error": "agy not installed in PATH or ~/.local/bin"})
                return
            p = subprocess.run([agy_bin, "update"], capture_output=True, text=True, timeout=30)
            self._send(200, {"ok": p.returncode == 0, "output": ((p.stdout or "") + "\n" + (p.stderr or "")).strip()[:2000]})
            return

        if path == "/api/cli/run":
            cli = str(body.get("cli", "agy")).strip()
            raw_args = body.get("args", ["--version"])
            args_list = [str(a) for a in raw_args] if isinstance(raw_args, list) else str(raw_args).split()
            if cli == "install_agy":
                res = run_shell_command("curl -fSL --connect-timeout 20 --max-time 600 https://antigravity.google/cli/install.sh | bash", timeout_sec=600)
                self._send(200, res)
                return
            bin_p = _find_bin(cli)
            if not bin_p:
                self._send(200, {"ok": False, "exit_code": 127, "error": f"{cli} binary not found in Termux PATH"})
                return
            if body.get("background"):
                proc = subprocess.Popen([bin_p, *args_list], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                self._send(200, {"ok": True, "background": True, "pid": proc.pid, "output": f"Started {cli} (PID {proc.pid})"})
                return
            p = subprocess.run([bin_p, *args_list], capture_output=True, text=True, timeout=min(90, int(body.get("timeout_sec") or 30)))
            self._send(200, {"ok": p.returncode == 0, "exit_code": p.returncode, "bin": bin_p, "output": ((p.stdout or "") + "\n" + (p.stderr or "")).strip()[:4000]})
            return

        if path == "/api/agy/login":
            add_f = bool(body.get("add_account") if "add_account" in body else body.get("add", False))
            self._send(200, AGY.start_login(add_account=add_f))
            return
        if path == "/api/agy/login/code":
            self._send(200, AGY.submit_login_code(str(body.get("code") or "")))
            return
        if path == "/api/agy/account/snapshot":
            self._send(200, AGY.snapshot_account(str(body.get("label") or "")))
            return
        if path == "/api/agy/account/switch":
            self._send(200, AGY.switch_account(str(body.get("email") or body.get("id") or "")))
            return
        if path == "/api/agy/account/delete":
            self._send(200, AGY.delete_account(str(body.get("email") or body.get("id") or "")))
            return
        if path == "/api/agy/sync-mcp":
            extra_m = body.get("mcp_sync_entries") if isinstance(body.get("mcp_sync_entries"), list) else None
            srv_port = int(self.server.server_address[1]) if hasattr(self.server, "server_address") else 18765
            synced = sync_agy_mcp_config(extra_mcps=extra_m, bridge_url=f"http://127.0.0.1:{srv_port}/mcp")
            self._send(200, {"ok": True, "synced": synced})
            return
        if path == "/mcp":
            rpc_id = body.get("id")
            meth = str(body.get("method") or "")
            params = body.get("params") if isinstance(body.get("params"), dict) else {}
            if meth == "initialize":
                self._send(200, {
                    "jsonrpc": "2.0",
                    "id": rpc_id,
                    "result": {
                        "protocolVersion": "2024-11-05",
                        "capabilities": {"tools": {"listChanged": True}},
                        "serverInfo": {"name": "jarvis_os", "version": "8.4.6"},
                    },
                })
                return
            if meth == "notifications/initialized":
                self._send(200, {"jsonrpc": "2.0", "id": rpc_id, "result": {}})
                return
            if meth == "tools/list":
                mcp_tools = [
                    {"name": "jarvis_mcp_search", "description": "Search synced/cached JarvisOS MCP servers (incl. Ootto, Meta, IG, FB, Monetag, fal, Canva, GitHub).", "inputSchema": {"type": "object", "properties": {"query": {"type": "string"}}, "required": ["query"]}},
                    {"name": "jarvis_mcp_call", "description": "Invoke ANY MCP server by ID or name (HTTP/OAuth/Stdio).", "inputSchema": {"type": "object", "properties": {"server_id": {"type": "string"}, "method": {"type": "string"}, "tool_name": {"type": "string"}, "arguments": {"type": "object"}}, "required": ["server_id"]}},
                    {"name": "jarvis_use_skill_plugin", "description": "Search, auto-match & load 14,020+ Skills, Plugins & Agents (OpenMontage, artemnovitckii/claude-animation-skills Three.js 3D/2D reels, Monetag SDK, ECC, OpenClaw).", "inputSchema": {"type": "object", "properties": {"op": {"type": "string"}, "query": {"type": "string"}, "item_id": {"type": "string"}, "kind": {"type": "string"}}, "required": ["op"]}},
                    {"name": "jarvis_ffmpeg_video", "description": "Local zero-key FFmpeg + @remotion/three video editor (probe, crop_vertical, trim, concat, xfade_merge, reel_from_slides, burn_captions, normalize_audio, extract_frames, remotion_three_init, remotion_three_render).", "inputSchema": {"type": "object", "properties": {"op": {"type": "string"}, "input_path": {"type": "string"}, "inputs": {"type": "array", "items": {"type": "string"}}, "output_path": {"type": "string"}, "prompt": {"type": "string"}, "transition": {"type": "string"}, "text": {"type": "string"}, "narration": {"type": "string"}, "aspect": {"type": "integer"}, "duration_sec": {"type": "number"}}, "required": ["op"]}},
                    {"name": "jarvis_spawn_swarm", "description": "Dispatch up to 10 AI agents in parallel for a single task and return merged results.", "inputSchema": {"type": "object", "properties": {"task": {"type": "string"}, "count": {"type": "integer"}, "roles": {"type": "array", "items": {"type": "string"}}}, "required": ["task"]}},
                    {"name": "jarvis_create_video", "description": "Render Three.js 3D Hybrid (`threejs_3d`), @remotion/three (`remotion_three`), 2D motion-graphics (`html_motion`), documentary or AI video MP4 and return playable path.", "inputSchema": {"type": "object", "properties": {"prompt": {"type": "string"}, "reference_url": {"type": "string"}, "video_engine": {"type": "string"}, "voice_persona": {"type": "string"}, "duration_sec": {"type": "integer"}}, "required": ["prompt"]}},
                    {"name": "jarvis_remove_watermark", "description": "Remove company watermarks/logos (HeyGen, InVideo, Runway, Kling, etc.) from video path or URL.", "inputSchema": {"type": "object", "properties": {"video_path_or_url": {"type": "string"}, "company": {"type": "string"}, "regions": {"type": "string"}}, "required": ["video_path_or_url"]}},
                    {"name": "jarvis_browser_action", "description": "Control JarvisOS Brain+Eyes GeckoView browser invisibly (open, snapshot, screenshot, click ref or xy:x,y, type, submit, press_key combos, colab_run Monaco Colab cell runner, hover, select_option, scroll, wait_for, list_profiles, save_profile, switch_profile, new_profile, delete_profile)", "inputSchema": {"type": "object", "properties": {"op": {"type": "string"}, "url": {"type": "string"}, "ref": {"type": "string"}, "text": {"type": "string"}, "script": {"type": "string"}}, "required": ["op"]}},
                ]
                self._send(200, {"jsonrpc": "2.0", "id": rpc_id, "result": {"tools": mcp_tools}})
                return
            if meth == "tools/call":
                t_name = str(params.get("name") or "")
                t_args = params.get("arguments") if isinstance(params.get("arguments"), dict) else {}
                mapped = {
                    "jarvis_mcp_search": "mcp_call",
                    "jarvis_mcp_call": "mcp_call",
                    "jarvis_use_skill_plugin": "use_skill_plugin",
                    "jarvis_ffmpeg_video": "ffmpeg_video",
                    "jarvis_spawn_swarm": "spawn_swarm",
                    "jarvis_create_video": "create_video",
                    "jarvis_social_campaign": "social_campaign",
                    "jarvis_platform_action": "platform_action",
                    "jarvis_remove_watermark": "remove_video_watermark",
                    "jarvis_browser_action": "browser_action",
                }.get(t_name, t_name)
                if t_name == "jarvis_mcp_search":
                    t_args = {"server_id": "search", "method": "search", "tool_name": str(t_args.get("query") or "")}
                if mapped == "browser_action" and getattr(STATE, "browser_rpc_url", ""):
                    try:
                        b_req = urllib.request.Request(
                            STATE.browser_rpc_url,
                            data=json.dumps({
                                "op": str(t_args.get("op") or "snapshot"),
                                "url": str(t_args.get("url") or ""),
                                "ref": str(t_args.get("ref") or ""),
                                "text": str(t_args.get("text") or ""),
                                "script": str(t_args.get("script") or ""),
                            }).encode("utf-8"),
                            headers={
                                "Content-Type": "application/json",
                                "X-Jarvis-Token": str(getattr(STATE, "browser_rpc_token", "")),
                            },
                            method="POST",
                        )
                        with urllib.request.urlopen(b_req, timeout=32) as br:
                            t_res = json.loads(br.read().decode("utf-8", "replace") or "{}")
                    except Exception as bex:
                        t_res = {"ok": False, "error": f"GeckoView RPC error: {bex}"}
                else:
                    t_res = execute_tool(mapped, t_args)
                self._send(200, {"jsonrpc": "2.0", "id": rpc_id, "result": {"content": [{"type": "text", "text": json.dumps(t_res, ensure_ascii=False)}], "structuredContent": t_res}})
                return
            self._send(200, {"jsonrpc": "2.0", "id": rpc_id, "error": {"code": -32601, "message": f"Unsupported MCP method: {meth}"}})
            return
        if path == "/api/agy/run":
            if body.get("browser_rpc_url"):
                STATE.browser_rpc_url = str(body.get("browser_rpc_url") or "")
            if body.get("browser_rpc_token"):
                STATE.browser_rpc_token = str(body.get("browser_rpc_token") or "")
            extra_m = body.get("mcp_sync_entries") if isinstance(body.get("mcp_sync_entries"), list) else None
            srv_port = int(self.server.server_address[1]) if hasattr(self.server, "server_address") else 18765
            sync_agy_mcp_config(extra_mcps=extra_m, bridge_url=f"http://127.0.0.1:{srv_port}/mcp")
            self._send(200, AGY.start_job(
                prompt=str(body.get("prompt") or ""),
                cwd=str(body.get("cwd") or ""),
                model=str(body.get("model") or ""),
                effort=str(body.get("effort") or ""),
                conversation_id=str(body.get("conversation_id") or ""),
            ))
            return
        if path == "/api/agy/stop":
            self._send(200, AGY.stop_job(str(body.get("job_id") or body.get("id") or "")))
            return

        if path == "/api/power/acquire":
            _power_acquire(str(body.get("tag") or "jarvis"))
            self._send(200, {"ok": True, "active_tags": len(STATE.power_tags)})
            return
        if path == "/api/power/release":
            _power_release(str(body.get("tag") or ""), force_all=bool(body.get("all", False)))
            self._send(200, {"ok": True, "active_tags": len(STATE.power_tags)})
            return

        if path == "/api/media/inspect_url":
            ref_url = str(body.get("url") or "").strip()
            max_frames = max(1, min(6, int(body.get("max_frames") or 6)))
            if not ref_url.startswith(("http://", "https://")):
                self._send(200, {"ok": False, "error": "Invalid reference URL"})
                return
            _power_acquire("media_inspect")
            tmp_dir = Path.home() / ".jarvis-os" / "tmp_inspect" / uuid.uuid4().hex[:8]
            try:
                tmp_dir.mkdir(parents=True, exist_ok=True)
                title = ""
                desc = ""
                transcript = ""
                thumb_url = ""
                og_video = ""
                frames_b64: list[str] = []
                vid_file: Path | None = None
                dur_sec = 0

                yt_dlp = _find_bin("yt-dlp")
                ff_bin = _find_bin("ffmpeg")
                if yt_dlp:
                    try:
                        meta_p = subprocess.run(
                            [yt_dlp, "--no-warnings", "--dump-single-json", "--skip-download", ref_url],
                            capture_output=True, text=True, timeout=16,
                        )
                        if meta_p.returncode == 0 and meta_p.stdout.strip():
                            mj = json.loads(meta_p.stdout.strip().splitlines()[-1])
                            title = str(mj.get("title") or "")
                            desc = str(mj.get("description") or "")[:1800]
                            thumb_url = str(mj.get("thumbnail") or "")
                            dur_sec = int(mj.get("duration") or 0)
                        if ff_bin:
                            dl_out = str(tmp_dir / "clip.%(ext)s")
                            subprocess.run(
                                [yt_dlp, "--no-warnings", "-f", "worst[ext=mp4]/worst", "--max-filesize", "24M", "-o", dl_out, ref_url],
                                capture_output=True, text=True, timeout=24,
                            )
                            cands = sorted(tmp_dir.glob("clip.*"))
                            if cands:
                                vid_file = cands[0]
                    except Exception:
                        pass

                if not title or (not vid_file and not thumb_url):
                    try:
                        req = urllib.request.Request(ref_url, headers={"User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36"})
                        with urllib.request.urlopen(req, timeout=12) as resp:
                            raw_html = resp.read(250_000).decode("utf-8", errors="ignore")
                        if not title:
                            m_t = re.search(r'<meta[^>]+property=["\']og:title["\'][^>]+content=["\']([^"\']*)', raw_html, re.I) or re.search(r"<title[^>]*>(.*?)</title>", raw_html, re.I | re.S)
                            if m_t:
                                title = html.unescape(re.sub(r"\s+", " ", m_t.group(1))).strip()
                        if not desc:
                            m_d = re.search(r'<meta[^>]+(?:property|name)=["\'](?:og:description|description)["\'][^>]+content=["\']([^"\']*)', raw_html, re.I)
                            if m_d:
                                desc = html.unescape(m_d.group(1)).strip()[:1600]
                        if not thumb_url:
                            m_i = re.search(r'<meta[^>]+property=["\']og:image["\'][^>]+content=["\']([^"\']*)', raw_html, re.I)
                            if m_i:
                                thumb_url = html.unescape(m_i.group(1)).strip()
                        m_v = re.search(r'<meta[^>]+property=["\']og:video(?::url|:secure_url)?["\'][^>]+content=["\']([^"\']*)', raw_html, re.I)
                        if m_v:
                            og_video = html.unescape(m_v.group(1)).strip()
                        if og_video and not vid_file and og_video.startswith("http"):
                            vf = tmp_dir / "ogclip.mp4"
                            vreq = urllib.request.Request(og_video, headers={"User-Agent": "Mozilla/5.0"})
                            with urllib.request.urlopen(vreq, timeout=16) as vr:
                                vbytes = vr.read(20_000_000)
                                if len(vbytes) > 4096:
                                    vf.write_bytes(vbytes)
                                    vid_file = vf
                    except Exception:
                        pass

                if vid_file and ff_bin:
                    try:
                        fps_rate = max(0.15, min(2.0, max_frames / float(max(3, dur_sec or 10))))
                        subprocess.run(
                            [ff_bin, "-y", "-i", str(vid_file), "-vf", f"fps={fps_rate:.2f},scale=540:-2", "-frames:v", str(max_frames), str(tmp_dir / "frame_%02d.jpg")],
                            capture_output=True, timeout=18,
                        )
                        for fp in sorted(tmp_dir.glob("frame_*.jpg"))[:max_frames]:
                            frames_b64.append(base64.b64encode(fp.read_bytes()).decode("ascii"))
                    except Exception:
                        pass

                if not frames_b64 and thumb_url and thumb_url.startswith("http"):
                    try:
                        treq = urllib.request.Request(thumb_url, headers={"User-Agent": "Mozilla/5.0"})
                        with urllib.request.urlopen(treq, timeout=10) as tr:
                            tb = tr.read(4_000_000)
                            if len(tb) > 512:
                                frames_b64.append(base64.b64encode(tb).decode("ascii"))
                    except Exception:
                        pass

                self._send(200, {
                    "ok": bool(frames_b64 or title or desc),
                    "url": ref_url,
                    "title": title,
                    "description": desc,
                    "transcript": transcript,
                    "thumbnail_url": thumb_url,
                    "duration_sec": dur_sec,
                    "frames": frames_b64,
                    "motion_hint": "fast_cut" if len(frames_b64) >= 4 else "smooth_drift",
                })
            except Exception as ex:
                self._send(200, {"ok": False, "error": str(ex)[:300]})
            finally:
                _power_release("media_inspect")
                shutil.rmtree(tmp_dir, ignore_errors=True)
            return

        if path == "/api/pty/start":
            sid = "pty-" + uuid.uuid4().hex[:8]
            shell = _find_bin("bash") or _find_bin("sh") or "/system/bin/sh"
            cwd = str(STATE.resolve_path(str(body.get("cwd") or "")))
            if not os.path.isdir(cwd):
                cwd = str(Path.home())
            rows = int(body.get("rows") or 32)
            cols = int(body.get("cols") or 80)
            STATE.pty_sessions[sid] = PtySession(sid, shell, cwd, rows, cols)
            self._send(200, {"ok": True, "session_id": sid, "shell": shell, "cwd": cwd})
            return

        if path == "/api/pty/io":
            sid = str(body.get("session_id", ""))
            sess = STATE.pty_sessions.get(sid)
            if not sess:
                self._send(404, {"ok": False, "error": "Unknown PTY session"})
                return
            inp = body.get("input", "")
            if inp:
                sess.write(str(inp))
                time.sleep(0.04)
            out = sess.drain()
            self._send(200, {"ok": True, "output": out, "done": sess.done, "exit_code": sess.exit_code})
            return

        if path == "/api/pty/resize":
            sess = STATE.pty_sessions.get(str(body.get("session_id", "")))
            if sess:
                sess.resize(int(body.get("rows") or 32), int(body.get("cols") or 80))
            self._send(200, {"ok": bool(sess)})
            return

        if path == "/api/antigem/import":
            cid = str(body.get("id") or body.get("chat_id") or "")
            max_m = int(body.get("max_messages") or 120)
            self._send(200, export_antigem_chat(chat_id=cid, max_messages=max_m))
            return

        if path == "/api/pty/close":
            sid = str(body.get("session_id", ""))
            sess = STATE.pty_sessions.pop(sid, None)
            if sess:
                sess.kill()
            self._send(200, {"ok": True})
            return

        self._send(404, {"ok": False, "error": f"Unknown POST {path}"})

    def log_message(self, fmt: str, *args: Any) -> None:
        return


class ThreadedServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def main() -> None:
    import sys
    try:
        signal.signal(signal.SIGHUP, signal.SIG_IGN)
        signal.signal(signal.SIGPIPE, signal.SIG_IGN)
    except Exception:
        pass
    bridge_env = _detect_bridge_env()
    req_port = 0
    for idx, a in enumerate(sys.argv[1:]):
        if a == "--port" and idx + 2 <= len(sys.argv[1:]):
            try:
                req_port = int(sys.argv[1:][idx + 1])
            except ValueError:
                pass
    bdir = Path.home() / ".jarvis-bridge"
    bdir.mkdir(parents=True, exist_ok=True)
    lock_fh = None
    try:
        lock_fh = open(bdir / "bridge.lock", "w", encoding="utf-8")
        fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        lock_fh.write(str(os.getpid()))
        lock_fh.flush()
    except OSError:
        # Another bridge for this exact user home is already alive; exit cleanly instead of fighting ports.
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

    if bridge_env == "antigem":
        # Strictly isolate AntiGem from JarvisOS/Termux ports 18765..18789
        candidates = [18795, 18796, 18797, 18798, 18799]
    elif bridge_env == "termux":
        # Dedicated Termux bridge ports 18775..18779 first so legacy 18765 never collides
        base_cands = [18775, 18776, 18777, 18778, 18779, 18765, 18766, 18767, 18768, 18769]
        candidates = ([req_port] + [c for c in base_cands if c != req_port]) if req_port and req_port != 18765 else base_cands
    elif bridge_env == "jarvis_builtin":
        candidates = [18785, 18786, 18787, 18788, 18789]
    else:
        base_cands = [18765, 18766, 18767, 18768, 18769, 18775, 18776]
        candidates = ([req_port] + [c for c in base_cands if c != req_port]) if req_port else base_cands

    srv = None
    chosen = candidates[0]
    for cand in candidates:
        try:
            srv = ThreadedServer(("127.0.0.1", cand), Handler)
            chosen = cand
            break
        except OSError:
            continue
    if srv is None:
        raise RuntimeError("No free localhost bridge port for JarvisOS bridge")
    url = f"http://127.0.0.1:{chosen}"
    try:
        (bdir / "url").write_text(url, encoding="utf-8")
        (bdir / "bridge.pid").write_text(str(os.getpid()), encoding="utf-8")
        if bridge_env == "antigem":
            dl_ag = Path("/sdcard/Download/.jarvis-antigem-bridge-url")
            if dl_ag.parent.is_dir():
                dl_ag.write_text(url, encoding="utf-8")
        elif bridge_env == "termux":
            dl_tmx = Path("/sdcard/Download/.jarvis-termux-bridge-url")
            dl_pub = Path("/sdcard/Download/.jarvis-bridge-url")
            if dl_tmx.parent.is_dir():
                dl_tmx.write_text(url, encoding="utf-8")
                dl_pub.write_text(url, encoding="utf-8")
        elif bridge_env != "jarvis_builtin":
            dl_pub = Path("/sdcard/Download/.jarvis-bridge-url")
            if dl_pub.parent.is_dir():
                dl_pub.write_text(url, encoding="utf-8")
        if bridge_env != "antigem":
            sync_agy_mcp_config(bridge_url=f"{url}/mcp")
    except Exception:
        pass
    print(f"JarvisOS Bridge ({bridge_env}) running on {url}")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()
        if lock_fh is not None:
            try:
                lock_fh.close()
            except Exception:
                pass


if __name__ == "__main__":
    main()
