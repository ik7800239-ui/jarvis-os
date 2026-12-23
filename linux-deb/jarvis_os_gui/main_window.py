"""Adaptive Low-RAM Starry Night Desktop Host for JarvisOS Linux (.deb).

Renders the exact 1:1 Android Starry Night `ui/index.html` + `JarvisDesktopBridge`
using:
  1. PyQt5 `QWebEngineView` (when `python3-pyqt5.qtwebengine` is installed),
  2. GTK3 `WebKit2.WebView` (lightweight ~50 MB option when `gir1.2-webkit2-*` is present), or
  3. Zero-bloat universal fallback: standalone browser `--app=http://127.0.0.1:<port>/`
     paired with the ultra-light PyQt5 Starry Night Dock & `FloatingMiniOrbWindow` (<25 MB RAM).
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import threading
from typing import Any

from PyQt5.QtCore import Qt, QUrl, pyqtSignal
from PyQt5.QtWidgets import (
    QApplication,
    QFileDialog,
    QHBoxLayout,
    QLabel,
    QMainWindow,
    QPushButton,
    QVBoxLayout,
    QWidget,
)

from jarvis_os_core.agent import JarvisAgent

from .desktop_bridge import (
    JarvisDesktopBridge,
    open_url_in_external_browser,
    start_desktop_bridge_server,
)
from .pet_widget import AnimatedPetWidget, FloatingMiniOrbWindow

_WEBENGINE_AVAILABLE = False
try:
    from PyQt5.QtWebEngineWidgets import QWebEnginePage, QWebEngineSettings, QWebEngineView
    _WEBENGINE_AVAILABLE = True
except Exception:
    QWebEnginePage = object  # type: ignore[misc,assignment]
    QWebEngineView = None  # type: ignore[misc,assignment]


def _detect_gtk_webkit() -> bool:
    try:
        import gi
        for ver in ("4.1", "4.0"):
            try:
                gi.require_version("Gtk", "3.0")
                gi.require_version("WebKit2", ver)
                from gi.repository import Gtk, WebKit2  # noqa: F401
                return True
            except Exception:
                continue
    except Exception:
        pass
    return False


def launch_app_browser_window(url: str) -> bool:
    """Launch Starry Night UI in a sleek frameless Chromium/Chrome `--app=` window or default browser."""
    for browser_bin in (
        "chromium",
        "chromium-browser",
        "google-chrome",
        "google-chrome-stable",
        "brave-browser",
        "microsoft-edge",
        "vivaldi",
    ):
        found = shutil.which(browser_bin)
        if found:
            try:
                subprocess.Popen(
                    [found, f"--app={url}", "--new-window"],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    start_new_session=True,
                )
                return True
            except Exception:
                pass
    return open_url_in_external_browser(url)


if _WEBENGINE_AVAILABLE:
    class _JarvisWebPage(QWebEnginePage):
        """Enforces opening external/OAuth URLs in the user's default OS browser."""

        def __init__(self, local_origin: str, parent: Any = None) -> None:
            super().__init__(parent)
            self._local_origin = local_origin

        def acceptNavigationRequest(self, url: QUrl, nav_type: Any, is_main_frame: bool) -> bool:  # noqa: N802
            url_str = url.toString()
            if is_main_frame and url_str.startswith(("http://", "https://")) and not url_str.startswith(self._local_origin):
                open_url_in_external_browser(url_str)
                return False
            return super().acceptNavigationRequest(url, nav_type, is_main_frame)

        def createWindow(self, win_type: Any):  # noqa: N802
            popup = _JarvisExternalRedirectPage(self)
            return popup


    class _JarvisExternalRedirectPage(QWebEnginePage):
        """Captures `window.open(...)` / `target=_blank` and routes to external OS browser."""

        def acceptNavigationRequest(self, url: QUrl, nav_type: Any, is_main_frame: bool) -> bool:  # noqa: N802
            url_str = url.toString()
            if url_str.startswith(("http://", "https://")):
                open_url_in_external_browser(url_str)
            self.deleteLater()
            return False


class JarvisMainWindow(QMainWindow):
    """Exact Starry Night JarvisOS Desktop Host Window with Floating Mini-Orb support."""

    toggle_orb_signal = pyqtSignal()
    pick_file_signal = pyqtSignal(str)
    copy_clipboard_signal = pyqtSignal(str)
    orb_reply_signal = pyqtSignal(str, str)

    def __init__(self, agent: JarvisAgent) -> None:
        super().__init__()
        self.agent = agent
        self._mini_orb: FloatingMiniOrbWindow | None = None
        self._gtk_proc: subprocess.Popen[bytes] | None = None
        self._picked_path_result = ""
        self._pick_done = threading.Event()

        self.bridge = JarvisDesktopBridge(
            agent=agent,
            on_toggle_floating_orb=self.toggle_orb_signal.emit,
            on_pick_file=self._pick_file_threadsafe,
            on_copy_clipboard=self.copy_clipboard_signal.emit,
        )
        self.http_server, self.port = start_desktop_bridge_server(self.bridge, host="127.0.0.1", port=0)
        self.local_url = f"http://127.0.0.1:{self.port}/"

        self.toggle_orb_signal.connect(self._toggle_floating_orb)
        self.pick_file_signal.connect(self._open_qt_file_dialog)
        self.copy_clipboard_signal.connect(self._copy_to_qt_clipboard)
        self.orb_reply_signal.connect(self._on_orb_reply_ready)

        self.setWindowTitle("JarvisOS — Starry Night Desktop")
        self.setStyleSheet("QMainWindow { background: #0B1020; color: #F8FAFC; }")

        if _WEBENGINE_AVAILABLE:
            self._init_webengine_ui()
        else:
            self._init_lightweight_host_ui()

    def _init_webengine_ui(self) -> None:
        self.resize(1180, 780)
        self.webview = QWebEngineView(self)
        page = _JarvisWebPage(self.local_url, self.webview)
        settings = page.settings()
        settings.setAttribute(QWebEngineSettings.LocalContentCanAccessRemoteUrls, True)
        settings.setAttribute(QWebEngineSettings.JavascriptCanAccessClipboard, True)
        self.webview.setPage(page)
        self.webview.setUrl(QUrl(self.local_url))
        self.setCentralWidget(self.webview)

    def _init_lightweight_host_ui(self) -> None:
        # Compact low-RAM (<25MB) Cosmic Control Dock that launches the exact Starry Night UI
        # in GTK3 WebKit2 (if present) or Chromium `--app=` / Default Browser.
        self.resize(440, 210)
        central = QWidget(self)
        central.setStyleSheet(
            "QWidget { background: #0B1020; color: #F8FAFC; font-family: sans-serif; }"
            "QPushButton { background: #6366F1; color: #FFFFFF; border: none; border-radius: 10px; padding: 8px 14px; font-weight: bold; }"
            "QPushButton:hover { background: #4F46E5; }"
            "QPushButton#sec { background: #161E35; border: 1px solid rgba(255,255,255,0.14); color: #E2E8F0; }"
        )
        lay = QVBoxLayout(central)
        lay.setContentsMargins(16, 14, 16, 14)
        lay.setSpacing(10)

        top = QHBoxLayout()
        pet_cfg = self._load_pet_cfg()
        self.pet_widget = AnimatedPetWidget(pet_cfg, central)
        self.pet_widget.setFixedSize(48, 48)
        self.pet_widget.clicked.connect(self._toggle_floating_orb)
        top.addWidget(self.pet_widget)

        info_col = QVBoxLayout()
        lbl_t = QLabel("JarvisOS Desktop Engine LIVE")
        lbl_t.setStyleSheet("font-size: 15px; font-weight: bold; color: #F8FAFC;")
        lbl_u = QLabel(f"Starry Night UI serving at {self.local_url}")
        lbl_u.setStyleSheet("font-size: 12px; color: #94A3B8;")
        lbl_u.setTextInteractionFlags(Qt.TextSelectableByMouse)
        info_col.addWidget(lbl_t)
        info_col.addWidget(lbl_u)
        top.addLayout(info_col, 1)
        lay.addLayout(top)

        btn_row = QHBoxLayout()
        btn_open = QPushButton("Open JarvisOS Window")
        btn_open.clicked.connect(self._open_starry_window)
        btn_orb = QPushButton("Floating Mini Orb")
        btn_orb.setObjectName("sec")
        btn_orb.clicked.connect(self._toggle_floating_orb)
        btn_row.addWidget(btn_open, 1)
        btn_row.addWidget(btn_orb)
        lay.addLayout(btn_row)

        tip = QLabel("Low-RAM Core 2 Duo mode • External OAuth always uses default browser.")
        tip.setStyleSheet("font-size: 11px; color: #64748B;")
        lay.addWidget(tip)
        self.setCentralWidget(central)

        self._open_starry_window()

    def _open_starry_window(self) -> None:
        if _detect_gtk_webkit():
            if self._gtk_proc and self._gtk_proc.poll() is None:
                return
            script = (
                "import gi, subprocess, shutil, sys\n"
                "for v in ('4.1','4.0'):\n"
                "  try:\n"
                "    gi.require_version('Gtk','3.0'); gi.require_version('WebKit2',v); break\n"
                "  except Exception: pass\n"
                "from gi.repository import Gtk, WebKit2\n"
                "win = Gtk.Window(title='JarvisOS — Starry Night')\n"
                "win.set_default_size(1120, 760)\n"
                "wv = WebKit2.WebView()\n"
                f"origin = {self.local_url!r}\n"
                "def _decide(view, dec, dt):\n"
                "  if dt == WebKit2.PolicyDecisionType.NEW_WINDOW_ACTION or dt == WebKit2.PolicyDecisionType.NAVIGATION_ACTION:\n"
                "    req = dec.get_request() if hasattr(dec, 'get_request') else dec.get_navigation_action().get_request()\n"
                "    u = req.get_uri()\n"
                "    if u.startswith(('http://','https://')) and not u.startswith(origin):\n"
                "      subprocess.Popen(['xdg-open', u]); dec.ignore(); return True\n"
                "  return False\n"
                "wv.connect('decide-policy', _decide)\n"
                "wv.load_uri(origin)\n"
                "win.add(wv); win.connect('destroy', Gtk.main_quit); win.show_all(); Gtk.main()\n"
            )
            self._gtk_proc = subprocess.Popen([sys.executable, "-c", script])
            return
        launch_app_browser_window(self.local_url)

    def _load_pet_cfg(self) -> dict[str, Any]:
        raw = self.agent.db.get_setting("active_pet", "")
        if raw:
            try:
                return dict(json.loads(raw))
            except Exception:
                pass
        return {"id": "goku", "name": "Goku", "color": "#f97316", "aura": "#facc15", "hair": "spiky", "enabled": True}

    def _toggle_floating_orb(self) -> None:
        if self._mini_orb and self._mini_orb.isVisible():
            self._mini_orb.hide()
            return
        if not self._mini_orb:
            self._mini_orb = FloatingMiniOrbWindow(self._load_pet_cfg())
            self._mini_orb.restore_requested.connect(self._restore_from_orb)
            self._mini_orb.quick_ask.connect(self._orb_quick_ask)
        else:
            self._mini_orb.pet.set_pet_config(self._load_pet_cfg())
        self._mini_orb.show()
        self._mini_orb.raise_()

    def _restore_from_orb(self) -> None:
        self.showNormal()
        self.raise_()
        self.activateWindow()
        if not _WEBENGINE_AVAILABLE:
            self._open_starry_window()

    def _orb_quick_ask(self, prompt: str) -> None:
        def _worker() -> None:
            try:
                threads = self.agent.db.list_threads("")
                tid = threads[0]["id"] if threads else self.agent.db.create_thread("Mini Orb Chat", "jarvis-os")["id"]
                res = self.agent.run_turn(tid, prompt)
                txt = str(res.get("content") or "")[:360] or "Done."
                self.orb_reply_signal.emit(txt, "JarvisOS Mini • Ready")
            except Exception as exc:
                self.orb_reply_signal.emit(f"Error: {exc}", "JarvisOS Mini • Error")

        threading.Thread(target=_worker, daemon=True).start()

    def _on_orb_reply_ready(self, text: str, status: str) -> None:
        if self._mini_orb:
            self._mini_orb.reply_lbl.setText(text)
            self._mini_orb.status_lbl.setText(status)

    def _pick_file_threadsafe(self, kind: str) -> str:
        self._picked_path_result = ""
        self._pick_done.clear()
        self.pick_file_signal.emit(kind)
        self._pick_done.wait(timeout=60)
        return self._picked_path_result

    def _open_qt_file_dialog(self, kind: str) -> None:
        try:
            filt = "All Files (*)"
            if kind == "image":
                filt = "Images (*.png *.jpg *.jpeg *.webp *.gif);;All Files (*)"
            elif kind == "video":
                filt = "Videos (*.mp4 *.webm *.mkv *.mov);;All Files (*)"
            path, _ = QFileDialog.getOpenFileName(self, f"Attach {kind.title()}", os.path.expanduser("~"), filt)
            self._picked_path_result = path or ""
        except Exception:
            self._picked_path_result = ""
        finally:
            self._pick_done.set()

    def _copy_to_qt_clipboard(self, text: str) -> None:
        cb = QApplication.clipboard()
        if cb:
            cb.setText(text)

    def closeEvent(self, event) -> None:  # noqa: N802
        if self._mini_orb:
            self._mini_orb.close()
        if self._gtk_proc and self._gtk_proc.poll() is None:
            self._gtk_proc.terminate()
        self.bridge.shutdown()
        try:
            self.http_server.shutdown()
            self.http_server.server_close()
        except Exception:
            pass
        super().closeEvent(event)
