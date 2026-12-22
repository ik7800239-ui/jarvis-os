"""Application entrypoint for JarvisOS PyQt5 Linux Desktop."""

from __future__ import annotations

import sys

from PyQt5.QtWidgets import QApplication

from jarvis_os_core.agent import JarvisAgent

from .main_window import JarvisMainWindow


def launch_gui() -> int:
    app = QApplication(sys.argv)
    app.setApplicationName("JarvisOS")
    agent = JarvisAgent()
    win = JarvisMainWindow(agent)
    win.show()
    return app.exec_()


if __name__ == "__main__":
    raise SystemExit(launch_gui())
