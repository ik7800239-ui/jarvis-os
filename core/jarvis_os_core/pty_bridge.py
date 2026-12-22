"""Cross-platform Linux PTY session helper for JarvisOS bridge server."""

from __future__ import annotations

import collections
import fcntl
import os
import pty
import select
import shutil
import signal
import struct
import subprocess
import termios
import threading
import time
import uuid
from pathlib import Path
from typing import Any


class PtySession:
    """Manages an interactive pseudo-terminal process and buffered output reader."""

    def __init__(self, sid: str, shell: str, cwd: str, rows: int = 32, cols: int = 80) -> None:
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
                    with self.lock:
                        self.buf.append(data.decode("utf-8", errors="replace"))
                if self.proc.poll() is not None:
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

    def close(self) -> None:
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


class PtyManager:
    """Stores active interactive PTY sessions keyed by session_id."""

    def __init__(self) -> None:
        self.sessions: dict[str, PtySession] = {}

    def start(self, cwd: str = "", rows: int = 32, cols: int = 80) -> dict[str, Any]:
        sid = "pty-" + uuid.uuid4().hex[:8]
        shell = shutil.which("bash") or shutil.which("sh") or "/system/bin/sh"
        work_dir = os.path.expanduser(cwd or str(Path.home()))
        if not os.path.isdir(work_dir):
            work_dir = str(Path.home())
        sess = PtySession(sid, shell, work_dir, rows=rows, cols=cols)
        self.sessions[sid] = sess
        return {"ok": True, "session_id": sid, "shell": shell, "cwd": work_dir}

    def io(self, sid: str, inp: str = "") -> dict[str, Any] | None:
        sess = self.sessions.get(sid)
        if not sess:
            return None
        if inp:
            sess.write(inp)
            time.sleep(0.04)
        return {"ok": True, "output": sess.drain(), "done": sess.done, "exit_code": sess.exit_code}

    def resize(self, sid: str, rows: int, cols: int) -> bool:
        sess = self.sessions.get(sid)
        if not sess:
            return False
        sess.resize(rows, cols)
        return True

    def close(self, sid: str) -> None:
        sess = self.sessions.pop(sid, None)
        if sess:
            sess.close()

    def close_all(self) -> None:
        for sid in list(self.sessions):
            self.close(sid)
