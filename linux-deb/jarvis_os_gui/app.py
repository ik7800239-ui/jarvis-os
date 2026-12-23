"""JarvisOS Desktop Application Entrypoint (Core 2 Duo / 2GB RAM optimized)."""

from __future__ import annotations

import os
import sys

# Keep Chromium/WebEngine memory footprint low on older Core 2 Duo / 2GB RAM PCs
os.environ.setdefault("QTWEBENGINE_CHROMIUM_FLAGS", "--disable-dev-shm-usage --disable-gpu-sandbox --js-flags=--max-old-space-size=256")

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
