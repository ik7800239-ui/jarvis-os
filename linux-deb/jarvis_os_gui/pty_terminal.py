"""Lightweight PTY Bash Terminal Widget for Linux Desktop (.deb)."""

from __future__ import annotations

import os
import pty
import re
import signal
import subprocess
import threading

from PyQt5.QtCore import pyqtSignal
from PyQt5.QtGui import QFont
from PyQt5.QtWidgets import QHBoxLayout, QLineEdit, QPlainTextEdit, QPushButton, QVBoxLayout, QWidget

ANSI_ESCAPE_RE = re.compile(r"\x1B(?:[@-Z\\-_]|\[[0-?]*[ -/]*[@-~])")


class PtyTerminalWidget(QWidget):
    """Real Linux PTY shell inside PyQt5 with minimal CPU overhead."""

    output_received = pyqtSignal(str)

    def __init__(self, cwd: str | None = None, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self.cwd = cwd or os.path.expanduser("~/projects")
        if not os.path.isdir(self.cwd):
            self.cwd = os.path.expanduser("~")
        self._master_fd: int | None = None
        self._proc: subprocess.Popen | None = None

        lay = QVBoxLayout(self)
        lay.setContentsMargins(6, 6, 6, 6)

        bar = QHBoxLayout()
        for label, cmd in [
            ("Ctrl+C", "\x03"),
            ("ls -la", "ls -la\n"),
            ("git status", "git status\n"),
            ("jarvis-os doctor", "jarvis-os doctor\n"),
            ("Clear", "__CLEAR__"),
        ]:
            b = QPushButton(label)
            b.clicked.connect(lambda _checked=False, c=cmd: self._quick(c))
            bar.addWidget(b)
        bar.addStretch(1)
        lay.addLayout(bar)

        self.view = QPlainTextEdit()
        self.view.setReadOnly(True)
        self.view.setMaximumBlockCount(1500)
        self.view.setFont(QFont("Monospace", 10))
        self.view.setStyleSheet("background: #050914; color: #e2e8f0; border: 1px solid #1e293b; border-radius: 8px;")
        lay.addWidget(self.view, 1)

        inp_row = QHBoxLayout()
        self.cmd_input = QLineEdit()
        self.cmd_input.setFont(QFont("Monospace", 10))
        self.cmd_input.setPlaceholderText("Type bash command and press Enter...")
        self.cmd_input.returnPressed.connect(self._send_line)
        btn_run = QPushButton("Run")
        btn_run.clicked.connect(self._send_line)
        inp_row.addWidget(self.cmd_input, 1)
        inp_row.addWidget(btn_run)
        lay.addLayout(inp_row)

        self.output_received.connect(self._append_text)
        self.start_shell()

    def start_shell(self) -> None:
        if self._proc and self._proc.poll() is None:
            return
        master, slave = pty.openpty()
        self._master_fd = master
        shell = os.environ.get("SHELL", "/bin/bash")
        if not os.path.exists(shell):
            shell = "/bin/sh"
        self._proc = subprocess.Popen(
            [shell, "-i"],
            cwd=self.cwd,
            stdin=slave,
            stdout=slave,
            stderr=slave,
            preexec_fn=os.setsid,
            close_fds=True,
        )
        os.close(slave)

        def reader() -> None:
            while self._master_fd is not None:
                try:
                    data = os.read(self._master_fd, 4096)
                    if not data:
                        break
                    clean = ANSI_ESCAPE_RE.sub("", data.decode("utf-8", errors="replace"))
                    self.output_received.emit(clean)
                except OSError:
                    break

        threading.Thread(target=reader, daemon=True).start()

    def _append_text(self, chunk: str) -> None:
        cursor = self.view.textCursor()
        cursor.movePosition(cursor.End)
        cursor.insertText(chunk)
        self.view.setTextCursor(cursor)

    def _send_line(self) -> None:
        txt = self.cmd_input.text()
        self.cmd_input.clear()
        self.send_raw(txt + "\n")

    def _quick(self, code: str) -> None:
        if code == "__CLEAR__":
            self.view.clear()
            return
        self.send_raw(code)

    def send_raw(self, text: str) -> None:
        if self._master_fd is not None:
            try:
                os.write(self._master_fd, text.encode("utf-8"))
            except OSError:
                pass

    def close_shell(self) -> None:
        if self._proc and self._proc.poll() is None:
            try:
                os.killpg(os.getpgid(self._proc.pid), signal.SIGTERM)
            except Exception:
                pass
        if self._master_fd is not None:
            try:
                os.close(self._master_fd)
            except OSError:
                pass
            self._master_fd = None
