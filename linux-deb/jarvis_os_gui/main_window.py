"""Main PyQt5 AntiGem-Parity Window for JarvisOS Linux Desktop (.deb)."""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import threading
from pathlib import Path
from typing import Any

from PyQt5.QtCore import Qt, pyqtSignal
from PyQt5.QtGui import QFont
from PyQt5.QtWidgets import (
    QApplication,
    QCheckBox,
    QComboBox,
    QFileDialog,
    QFrame,
    QHBoxLayout,
    QLabel,
    QListWidget,
    QListWidgetItem,
    QMainWindow,
    QMessageBox,
    QPlainTextEdit,
    QPushButton,
    QScrollArea,
    QSplitter,
    QTabWidget,
    QVBoxLayout,
    QWidget,
    QLineEdit,
)

from jarvis_os_core.agent import JarvisAgent
from jarvis_os_core.config import BUILTIN_AGENTS, BUILTIN_THEMES

from .pet_widget import AnimatedPetWidget, FloatingMiniOrbWindow
from .pty_terminal import PtyTerminalWidget
from .settings_dialog import SettingsDialog


class JarvisMainWindow(QMainWindow):
    """Lightweight AntiGem-style PyQt5 Desktop Workspace (Core 2 Duo + 2GB RAM safe)."""

    turn_finished = pyqtSignal(dict)
    turn_failed = pyqtSignal(str)
    agy_status_loaded = pyqtSignal(dict)

    def __init__(self, agent: JarvisAgent) -> None:
        super().__init__()
        self.agent = agent
        self.current_thread_id: str | None = None
        self.is_generating = False
        self._mini_orb: FloatingMiniOrbWindow | None = None
        self._agy_status: dict[str, Any] = {}

        self.setWindowTitle("JarvisOS — israil-ai")
        self.resize(1120, 720)

        central = QWidget()
        self.setCentralWidget(central)
        root_lay = QVBoxLayout(central)
        root_lay.setContentsMargins(6, 6, 6, 6)
        root_lay.setSpacing(6)

        # --- Top Header Bar (Hamburger, Account/Sync, PC Connect, IDE, Pet, Floating Orb, Settings) ---
        header = QHBoxLayout()
        self.btn_drawer = QPushButton("::")
        self.btn_drawer.setFixedWidth(36)
        self.btn_drawer.clicked.connect(self._toggle_drawer)

        self.lbl_brand = QLabel("JarvisOS")
        self.lbl_brand.setStyleSheet("font-weight: bold; font-size: 15px; color: #FFFFFF;")

        self.btn_agents = QPushButton("Agents")
        self.btn_agents.clicked.connect(lambda: self._open_settings(1))

        self.btn_accounts = QPushButton("Accounts / Vault")
        self.btn_accounts.clicked.connect(lambda: self._open_settings(0))

        self.btn_pc = QPushButton("PC / SSH")
        self.btn_pc.clicked.connect(lambda: self._open_settings(8))

        self.btn_ide = QPushButton("</>")
        self.btn_ide.setToolTip("Open IDE & Checkpoints")
        self.btn_ide.clicked.connect(lambda: self.tabs.setCurrentIndex(1))

        self.pet_widget = AnimatedPetWidget(self._load_pet_cfg(), self)
        self.pet_widget.setFixedSize(40, 40)
        self.pet_widget.clicked.connect(lambda: self._open_settings(4))

        self.btn_float = QPushButton("Orb Mode")
        self.btn_float.clicked.connect(self._toggle_floating_orb)

        self.btn_settings = QPushButton("Settings")
        self.btn_settings.clicked.connect(lambda: self._open_settings(0))

        header.addWidget(self.btn_drawer)
        header.addWidget(self.lbl_brand)
        header.addStretch(1)
        header.addWidget(self.btn_agents)
        header.addWidget(self.btn_accounts)
        header.addWidget(self.btn_pc)
        header.addWidget(self.btn_ide)
        header.addWidget(self.pet_widget)
        header.addWidget(self.btn_float)
        header.addWidget(self.btn_settings)
        root_lay.addLayout(header)

        # --- Splitter: Left Drawer (Unified History) + Right Tabs Workspace ---
        self.splitter = QSplitter(Qt.Horizontal)
        self.drawer = QFrame()
        self.drawer.setMaximumWidth(280)
        d_lay = QVBoxLayout(self.drawer)
        d_lay.setContentsMargins(4, 4, 4, 4)

        btn_new = QPushButton("+ New Chat")
        btn_new.clicked.connect(self._new_chat)
        self.chat_search = QLineEdit()
        self.chat_search.setPlaceholderText("Search all history...")
        self.chat_search.textChanged.connect(self._refresh_threads)
        self.chk_group = QCheckBox("Group by Project")
        self.chk_group.toggled.connect(self._refresh_threads)

        self.thread_list = QListWidget()
        self.thread_list.itemClicked.connect(self._select_thread_item)

        d_bottom = QPushButton("All Settings")
        d_bottom.clicked.connect(lambda: self._open_settings(0))

        d_lay.addWidget(btn_new)
        d_lay.addWidget(self.chat_search)
        d_lay.addWidget(self.chk_group)
        d_lay.addWidget(self.thread_list, 1)
        d_lay.addWidget(d_bottom)

        # Right Workspace Tabs (Chat, IDE + Checkpoints, PTY Terminal, Browser, Files, Notes)
        self.tabs = QTabWidget()
        self.tabs.addTab(self._build_chat_tab(), "Chat")
        self.tabs.addTab(self._build_ide_tab(), "IDE & Git")
        self.terminal_widget = PtyTerminalWidget()
        self.tabs.addTab(self.terminal_widget, "Terminal")
        self.tabs.addTab(self._build_browser_tab(), "Browser Agent")
        self.tabs.addTab(self._build_files_tab(), "Files")
        self.tabs.addTab(self._build_notes_tab(), "Notes")

        self.splitter.addWidget(self.drawer)
        self.splitter.addWidget(self.tabs)
        self.splitter.setStretchFactor(1, 3)
        root_lay.addWidget(self.splitter, 1)

        self.turn_finished.connect(self._on_turn_finished)
        self.turn_failed.connect(self._on_turn_failed)
        self.agy_status_loaded.connect(self._on_agy_status_loaded)

        self._apply_active_theme()
        self._refresh_provider_dropdown()
        self._refresh_agy_status_async(False)
        threads = self.agent.db.list_threads()
        if threads:
            self.current_thread_id = threads[0]["id"]
        else:
            self.current_thread_id = self.agent.db.create_thread()["id"]
        self._refresh_threads()
        self._load_thread_messages()

    def _build_chat_tab(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)

        self.msg_scroll = QScrollArea()
        self.msg_scroll.setWidgetResizable(True)
        self.msg_container = QWidget()
        self.msg_lay = QVBoxLayout(self.msg_container)
        self.msg_lay.addStretch(1)
        self.msg_scroll.setWidget(self.msg_container)
        lay.addWidget(self.msg_scroll, 1)

        # Quick Mode Strip (AntiGem style: Turbo, Thinking, Token-Diet, Quick Screen Switchers)
        strip = QHBoxLayout()
        btn_turbo = QPushButton("Turbo Auto-Cascade")
        btn_turbo.clicked.connect(lambda: self.agent.db.set_setting("auto_switch_enabled", "1"))
        btn_diet = QPushButton("Context Token-Diet ON")
        btn_br = QPushButton("Browser")
        btn_br.clicked.connect(lambda: self.tabs.setCurrentIndex(3))
        btn_trm = QPushButton(">_ Terminal")
        btn_trm.clicked.connect(lambda: self.tabs.setCurrentIndex(2))
        btn_fls = QPushButton("Files")
        btn_fls.clicked.connect(lambda: self.tabs.setCurrentIndex(4))
        for b in (btn_turbo, btn_diet, btn_br, btn_trm, btn_fls):
            strip.addWidget(b)
        strip.addStretch(1)
        lay.addLayout(strip)

        # Bottom Compose Box with Agent + Model Pickers
        comp = QFrame()
        comp.setFrameShape(QFrame.StyledPanel)
        c_lay = QVBoxLayout(comp)

        top_c = QHBoxLayout()
        self.agent_combo = QComboBox()
        for ag in BUILTIN_AGENTS:
            self.agent_combo.addItem(ag["name"], ag["id"])
        cur_ag = self.agent.db.get_setting("active_agent", "antigravity")
        ag_idx = self.agent_combo.findData(cur_ag)
        if ag_idx >= 0:
            self.agent_combo.setCurrentIndex(ag_idx)
        self.agent_combo.currentIndexChanged.connect(self._on_agent_changed)

        self.provider_combo = QComboBox()
        self.provider_combo.currentIndexChanged.connect(self._on_provider_combo_changed)
        self.model_combo = QComboBox()
        self.model_combo.currentIndexChanged.connect(self._on_model_changed)
        self.lbl_status = QLabel("Zero-Amnesia Ready | Auto-Cascade ON")
        self.lbl_status.setStyleSheet("color: #67e8f9; font-size: 11px;")
        self.lbl_agy_quota = QLabel("")
        self.lbl_agy_quota.setStyleSheet("color: #34d399; font-family: Monospace; font-size: 11px; padding: 0 6px;")
        top_c.addWidget(QLabel("Agent:"))
        top_c.addWidget(self.agent_combo)
        top_c.addWidget(QLabel("Provider:"))
        top_c.addWidget(self.provider_combo)
        top_c.addWidget(QLabel("Model:"))
        top_c.addWidget(self.model_combo, 1)
        top_c.addWidget(self.lbl_agy_quota)
        top_c.addWidget(self.lbl_status)
        c_lay.addLayout(top_c)

        inp_row = QHBoxLayout()
        self.prompt_box = QPlainTextEdit()
        self.prompt_box.setMaximumHeight(82)
        self.prompt_box.setPlaceholderText("Ask anything, edit code, control browser, or run terminal tasks...")
        btn_attach = QPushButton("+ Attach")
        btn_attach.setToolTip("Attach File Path")
        btn_attach.clicked.connect(self._attach_file)
        self.btn_queue = QPushButton("+ Queue")
        self.btn_queue.setToolTip("Add to persistent message queue")
        self.btn_queue.clicked.connect(self._enqueue_prompt)
        self.btn_send = QPushButton("Send")
        self.btn_send.clicked.connect(self._send_prompt)
        inp_row.addWidget(self.prompt_box, 1)
        inp_row.addWidget(btn_attach)
        inp_row.addWidget(self.btn_queue)
        inp_row.addWidget(self.btn_send)
        c_lay.addLayout(inp_row)

        # Persistent Message Queue Strip
        self.queue_bar = QFrame()
        q_lay = QHBoxLayout(self.queue_bar)
        q_lay.setContentsMargins(6, 4, 6, 4)
        self.lbl_queue = QLabel("Queue (0)")
        self.chk_auto_queue = QCheckBox("Auto-Send")
        self.chk_auto_queue.setChecked(True)
        btn_q_run = QPushButton("Run Next")
        btn_q_run.clicked.connect(self._run_next_queued)
        btn_q_clr = QPushButton("Clear")
        btn_q_clr.clicked.connect(self._clear_queue)
        q_lay.addWidget(self.lbl_queue, 1)
        q_lay.addWidget(self.chk_auto_queue)
        q_lay.addWidget(btn_q_run)
        q_lay.addWidget(btn_q_clr)
        self.queue_bar.setVisible(False)
        lay.addWidget(self.queue_bar)
        lay.addWidget(comp)
        return w

    def _build_ide_tab(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        bar = QHBoxLayout()
        self.ide_path = QLineEdit(os.path.expanduser("~/projects"))
        btn_open = QPushButton("Open File")
        btn_open.clicked.connect(self._ide_open)
        btn_save = QPushButton("Save File")
        btn_save.clicked.connect(self._ide_save)
        bar.addWidget(self.ide_path, 1)
        bar.addWidget(btn_open)
        bar.addWidget(btn_save)
        self.ide_editor = QPlainTextEdit()
        self.ide_editor.setFont(QFont("Monospace", 10))
        lay.addLayout(bar)
        lay.addWidget(self.ide_editor, 1)
        return w

    def _build_browser_tab(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        bar = QHBoxLayout()
        self.br_url = QLineEdit("https://ik7800239-ui.github.io/Jarvis-app/")
        btn_go = QPushButton("Agent Open & Snapshot")
        btn_go.clicked.connect(self._browser_open)
        bar.addWidget(self.br_url, 1)
        bar.addWidget(btn_go)
        self.br_view = QPlainTextEdit()
        self.br_view.setReadOnly(True)
        lay.addLayout(bar)
        lay.addWidget(self.br_view, 1)
        return w

    def _build_files_tab(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        bar = QHBoxLayout()
        self.files_dir = QLineEdit(os.path.expanduser("~/projects"))
        btn_go = QPushButton("Open Dir")
        btn_go.clicked.connect(self._reload_files_list)
        bar.addWidget(self.files_dir, 1)
        bar.addWidget(btn_go)
        self.files_list = QListWidget()
        self.files_list.itemDoubleClicked.connect(self._open_selected_file)
        lay.addLayout(bar)
        lay.addWidget(self.files_list, 1)
        self._reload_files_list()
        return w

    def _reload_files_list(self) -> None:
        self.files_list.clear()
        p = Path(os.path.expanduser(self.files_dir.text().strip() or "~"))
        if not p.is_dir():
            return
        self.files_list.addItem("[DIR] ..")
        for child in sorted(p.iterdir(), key=lambda x: (not x.is_dir(), x.name.lower()))[:120]:
            it = QListWidgetItem(("[DIR] " if child.is_dir() else "[FILE] ") + child.name)
            it.setData(Qt.UserRole, str(child))
            self.files_list.addItem(it)

    def _open_selected_file(self, item: QListWidgetItem) -> None:
        raw = item.data(Qt.UserRole)
        if not raw:
            cur = Path(self.files_dir.text().strip() or "~")
            self.files_dir.setText(str(cur.parent))
            self._reload_files_list()
            return
        target = Path(raw)
        if target.is_dir():
            self.files_dir.setText(str(target))
            self._reload_files_list()
        elif target.is_file():
            self.ide_path.setText(str(target))
            self._ide_open()
            self.tabs.setCurrentIndex(1)

    def _build_notes_tab(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        self.note_title = QLineEdit()
        self.note_title.setPlaceholderText("Note title...")
        self.note_body = QPlainTextEdit()
        btn_save = QPushButton("Save Note")
        btn_save.clicked.connect(self._save_note)
        lay.addWidget(self.note_title)
        lay.addWidget(self.note_body, 1)
        lay.addWidget(btn_save)
        return w

    def _load_pet_cfg(self) -> dict[str, Any]:
        try:
            return json.loads(self.agent.db.get_setting("active_pet", "{}"))
        except Exception:
            return {"id": "goku", "name": "Goku"}

    def _apply_active_theme(self) -> None:
        tid = self.agent.db.get_setting("theme_id", "starry_night")
        thm = next((t for t in BUILTIN_THEMES if t["id"] == tid), BUILTIN_THEMES[0])
        self.setStyleSheet(
            f"QMainWindow, QWidget {{ background: {thm['bg']}; color: {thm['text']}; font-family: Inter, Segoe UI, sans-serif; }}"
            f"QFrame, QListWidget, QPlainTextEdit, QLineEdit, QComboBox {{ background: {thm['surface']}; border: 1px solid rgba(255,255,255,0.09); border-radius: 12px; padding: 6px; }}"
            f"QComboBox::drop-down {{ border: none; width: 22px; }}"
            f"QPushButton {{ background: {thm['surface']}; border: 1px solid {thm['accent']}; color: {thm['text']}; border-radius: 12px; padding: 6px 12px; font-weight: bold; }}"
            f"QPushButton:hover {{ border-color: #22D3EE; background: #1e2948; }}"
            f"QTabBar::tab {{ background: {thm['surface']}; color: #8E9AB8; padding: 7px 14px; border-radius: 10px; margin-right: 4px; }}"
            f"QTabBar::tab:selected {{ background: {thm['accent']}; color: #FFFFFF; }}"
        )

    def _toggle_drawer(self) -> None:
        self.drawer.setVisible(not self.drawer.isVisible())

    def _open_settings(self, tab_idx: int) -> None:
        dlg = SettingsDialog(self.agent, self)
        dlg.cat_list.setCurrentRow(tab_idx)
        dlg.settings_updated.connect(self._on_settings_updated)
        dlg.exec_()

    def _on_settings_updated(self) -> None:
        self._apply_active_theme()
        self.pet_widget.set_pet_config(self._load_pet_cfg())
        cur_ag = self.agent.db.get_setting("active_agent", "antigravity")
        ag_idx = self.agent_combo.findData(cur_ag)
        if ag_idx >= 0:
            self.agent_combo.blockSignals(True)
            self.agent_combo.setCurrentIndex(ag_idx)
            self.agent_combo.blockSignals(False)
        self._refresh_provider_dropdown()
        self._refresh_agy_status_async(False)

    def _on_agent_changed(self) -> None:
        aid = self.agent_combo.currentData()
        if aid:
            self.agent.db.set_setting("active_agent", aid)
            self.lbl_status.setText(f"Active Agent -> {self.agent_combo.currentText()}")
            if aid == "antigravity":
                self._refresh_agy_status_async(False)

    def _refresh_agy_status_async(self, force_refresh: bool = False) -> None:
        def job() -> None:
            try:
                st = self.agent.agy.get_status(force_refresh=force_refresh)
                self.agy_status_loaded.emit(st)
            except Exception:
                pass
        threading.Thread(target=job, daemon=True).start()

    def _on_agy_status_loaded(self, st: dict[str, Any]) -> None:
        self._agy_status = st or {}
        if st.get("connected"):
            h5 = st.get("five_hour_left")
            d7 = st.get("seven_day_left")
            col = "#34d399" if (h5 is None or h5 >= 40) else ("#fbbf24" if h5 >= 15 else "#f87171")
            self.lbl_agy_quota.setStyleSheet(f"color: {col}; font-family: Monospace; font-size: 11px; padding: 0 6px;")
            txt = f"AGY 5h:{h5}% 7d:{d7}%" if (h5 is not None and d7 is not None) else f"AGY:{st.get('email', 'OAuth')}"
            self.lbl_agy_quota.setText(txt)
        elif st.get("installed"):
            self.lbl_agy_quota.setStyleSheet("color: #94a3b8; font-family: Monospace; font-size: 11px;")
            self.lbl_agy_quota.setText("AGY: Sign-In")
        else:
            self.lbl_agy_quota.setText("")
        if self.provider_combo.currentData() == "antigravity":
            self._populate_models_for_selected_provider()

    def _refresh_provider_dropdown(self) -> None:
        self.provider_combo.blockSignals(True)
        self.provider_combo.clear()
        self.provider_combo.addItem("Auto (All Connected)", "auto")
        self.provider_combo.addItem("Antigravity (Google OAuth)", "antigravity")
        for p in self.agent.db.list_providers():
            self.provider_combo.addItem(f"{p['short']} ({len(p.get('models', []))})", p["id"])
        active_p = self.agent.db.get_setting("active_provider", "auto")
        idx = self.provider_combo.findData(active_p)
        if idx >= 0:
            self.provider_combo.setCurrentIndex(idx)
        self.provider_combo.blockSignals(False)
        self._populate_models_for_selected_provider()

    def _populate_models_for_selected_provider(self) -> None:
        pid = self.provider_combo.currentData()
        self.model_combo.blockSignals(True)
        self.model_combo.clear()
        self.model_combo.addItem("Auto (Smart Cascade)", "auto")
        if pid == "antigravity":
            for m in self._agy_status.get("models") or self.agent.agy.get_status(False).get("models", []):
                self.model_combo.addItem(m.get("name") or m["id"], m["id"])
            active_m = self.agent.db.get_setting("active_model", "auto")
            idx = self.model_combo.findData(active_m)
            if idx >= 0:
                self.model_combo.setCurrentIndex(idx)
            self.model_combo.blockSignals(False)
            return
        p = self.agent.db.get_provider(pid) if (pid and pid != "auto") else None
        if p:
            for m in p.get("models", []) or p.get("fallback_models", []):
                self.model_combo.addItem(m.get("name") or m["id"], m["id"])
            active_m = self.agent.db.get_setting("active_model", "auto")
            idx = self.model_combo.findData(active_m)
            if idx >= 0:
                self.model_combo.setCurrentIndex(idx)
        self.model_combo.blockSignals(False)

    def _on_provider_combo_changed(self) -> None:
        self._populate_models_for_selected_provider()
        self._on_model_changed()

    def _on_model_changed(self) -> None:
        pid = self.provider_combo.currentData()
        mid = self.model_combo.currentData()
        if self.current_thread_id and pid and mid:
            self.agent.db.switch_thread_model(self.current_thread_id, pid, mid)
            self.lbl_status.setText(f"Switched -> {pid}/{mid} (Zero-Amnesia Active)")

    def _refresh_threads(self) -> None:
        self.thread_list.clear()
        threads = self.agent.db.list_threads(query=self.chat_search.text().strip())
        for th in threads:
            prefix = f"[{th['project_name']}] " if self.chk_group.isChecked() else ""
            item = QListWidgetItem(f"{prefix}{th['title']}\n  {th['active_provider']} • {th['backend_source']}")
            item.setData(Qt.UserRole, th["id"])
            self.thread_list.addItem(item)

    def _new_chat(self) -> None:
        th = self.agent.db.create_thread()
        self.current_thread_id = th["id"]
        self._refresh_threads()
        self._load_thread_messages()

    def _select_thread_item(self, item: QListWidgetItem) -> None:
        self.current_thread_id = item.data(Qt.UserRole)
        self._load_thread_messages()

    def _load_thread_messages(self) -> None:
        while self.msg_lay.count() > 1:
            it = self.msg_lay.takeAt(0)
            if it.widget():
                it.widget().deleteLater()
        if not self.current_thread_id:
            return
        for m in self.agent.db.get_messages(self.current_thread_id):
            if m["role"] == "tool" or (m["role"] == "assistant" and not m["content"] and m.get("tool_calls")):
                continue
            self._append_message_card(m)
        self._refresh_queue_ui()

    def _refresh_queue_ui(self) -> None:
        if not self.current_thread_id or not hasattr(self, "queue_bar"):
            return
        items = self.agent.db.list_queue(self.current_thread_id)
        if not items:
            self.queue_bar.setVisible(False)
            return
        preview = " | ".join(it["prompt"][:36] for it in items[:3])
        self.lbl_queue.setText(f"Message Queue ({len(items)}): {preview}")
        self.queue_bar.setVisible(True)

    def _enqueue_prompt(self) -> None:
        txt = self.prompt_box.toPlainText().strip()
        if not txt:
            return
        if not self.current_thread_id:
            self._new_chat()
        assert self.current_thread_id is not None
        self.prompt_box.clear()
        self.agent.db.enqueue_message(self.current_thread_id, txt)
        self._refresh_queue_ui()

    def _run_next_queued(self) -> None:
        if not self.current_thread_id or self.is_generating:
            return
        nxt = self.agent.db.pop_next_queued(self.current_thread_id)
        self._refresh_queue_ui()
        if nxt:
            self._send_prompt(override_text=nxt["prompt"])

    def _clear_queue(self) -> None:
        if not self.current_thread_id:
            return
        self.agent.db.clear_queue(self.current_thread_id)
        self._refresh_queue_ui()

    def _append_message_card(self, m: dict[str, Any]) -> None:
        card = QFrame()
        card.setFrameShape(QFrame.StyledPanel)
        v = QVBoxLayout(card)
        who = "You" if m["role"] == "user" else f"JarvisOS ({m.get('provider_id')}/{m.get('model_id')})"
        meta = QLabel(f"<b>{who}</b>" + (f" • Thought {(m['thought_ms'] / 1000):.1f}s" if m.get("thought_ms") else ""))
        v.addWidget(meta)

        if m.get("edited_files"):
            ef = QLabel("Edited: " + ", ".join(os.path.basename(x) for x in m["edited_files"]))
            ef.setStyleSheet("color: #34d399; font-size: 11px;")
            v.addWidget(ef)

        if m.get("steps"):
            step_lines = []
            for s in m["steps"]:
                tool_name = s.get("tool", "tool")
                out = s.get("output") or {}
                if tool_name == "run_command" and isinstance(out, dict):
                    step_lines.append(f"$ {out.get('command', 'bash')} [exit {out.get('exit_code', 0)}]\n{(out.get('output') or out.get('error') or '')[:320]}")
                elif tool_name == "search_web" and isinstance(out, dict) and isinstance(out.get("results"), list):
                    hits = "; ".join(f"{r.get('title', '')} ({r.get('url', '')})" for r in out["results"][:3])
                    step_lines.append(f"[Web Search: {out.get('query', '')}] {hits}")
                elif tool_name == "browser_action" and isinstance(out, dict):
                    step_lines.append(f"[Browser] {out.get('title', '')} {out.get('url', '')}")
                else:
                    step_lines.append(f"- {tool_name} -> {s.get('preview', '')[:140]}")
            st_lbl = QLabel("\n\n".join(step_lines))
            st_lbl.setWordWrap(True)
            st_lbl.setStyleSheet("color: #93c5fd; background: #080d1a; font-family: Monospace; font-size: 11px; padding: 6px; border-radius: 8px;")
            st_lbl.setTextInteractionFlags(Qt.TextSelectableByMouse)
            v.addWidget(st_lbl)

        body = QLabel(m["content"])
        body.setWordWrap(True)
        body.setTextInteractionFlags(Qt.TextSelectableByMouse)
        v.addWidget(body)

        if m["role"] == "assistant":
            tin = m.get("tokens_in", 0)
            tout = m.get("tokens_out", 0)
            tot = tin + tout
            pct = min(99, max(1, round((tot / 131072) * 100)))
            sec = f"{(m.get('thought_ms', 0) / 1000):.1f}s"
            tele = QLabel(f"In {tin} | Out {tout} | Total {tot} ({pct}%) | {sec} | {m.get('model_id', '')}")
            tele.setStyleSheet("color: #8E9AB8; font-family: Monospace; font-size: 11px;")
            v.addWidget(tele)

            acts = QHBoxLayout()
            btn_copy = QPushButton("Copy")
            btn_copy.clicked.connect(lambda _=False, t=m["content"]: QApplication.clipboard().setText(t))
            btn_speak = QPushButton("Speak")
            btn_speak.clicked.connect(lambda _=False, t=m["content"]: self._speak_tts(t))
            acts.addWidget(btn_copy)
            acts.addWidget(btn_speak)
            if m.get("edited_files"):
                btn_undo = QPushButton("Restore Checkpoint")
                btn_undo.clicked.connect(lambda _=False, mid=m["id"]: self._restore_cp(mid))
                acts.addWidget(btn_undo)
            acts.addStretch(1)
            v.addLayout(acts)

        self.msg_lay.insertWidget(self.msg_lay.count() - 1, card)

    def _speak_tts(self, text: str) -> None:
        tts_bin = shutil.which("spd-say") or shutil.which("espeak-ng") or shutil.which("espeak")
        if tts_bin:
            subprocess.Popen([tts_bin, text[:400]], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def _restore_cp(self, message_id: str) -> None:
        if not self.current_thread_id:
            return
        restored = self.agent.db.restore_file_checkpoint(self.current_thread_id, message_id)
        QMessageBox.information(self, "Checkpoint Restored", "Restored files:\n" + ("\n".join(restored) or "None"))

    def _attach_file(self) -> None:
        path, _ = QFileDialog.getOpenFileName(self, "Select File")
        if path:
            self.prompt_box.insertPlainText(f" {path} ")

    def _send_prompt(self, override_text: str = "") -> None:
        txt = override_text or self.prompt_box.toPlainText().strip()
        if not txt:
            return
        if self.is_generating:
            if not override_text:
                self._enqueue_prompt()
            return
        if not override_text:
            self.prompt_box.clear()
        if not self.current_thread_id:
            self._new_chat()
        assert self.current_thread_id is not None
        self.is_generating = True
        self.btn_send.setEnabled(False)
        self.lbl_status.setText("Thinking & executing tools...")
        tid = self.current_thread_id
        pid = self.provider_combo.currentData()
        mid = self.model_combo.currentData()

        def worker() -> None:
            try:
                res = self.agent.run_turn(tid, txt, provider_override=pid, model_override=mid)
                self.turn_finished.emit(res)
            except Exception as exc:
                self.turn_failed.emit(str(exc))

        threading.Thread(target=worker, daemon=True).start()

    def _on_turn_finished(self, res: dict[str, Any]) -> None:
        self.is_generating = False
        self.btn_send.setEnabled(True)
        self.lbl_status.setText(f"Done in {(res.get('thought_ms', 0) / 1000):.1f}s • {res.get('provider_id')}/{res.get('model_id')}")
        self._load_thread_messages()
        self._refresh_threads()
        if res.get("provider_id") == "antigravity":
            self._refresh_agy_status_async(True)
        if self._mini_orb and self._mini_orb.isVisible():
            self._mini_orb.reply_lbl.setText(res.get("content", "")[:240])
            self._mini_orb.status_lbl.setText("JarvisOS Mini • Ready")
        if hasattr(self, "chk_auto_queue") and self.chk_auto_queue.isChecked() and self.current_thread_id:
            if self.agent.db.list_queue(self.current_thread_id):
                self._run_next_queued()

    def _on_turn_failed(self, err: str) -> None:
        self.is_generating = False
        self.btn_send.setEnabled(True)
        self.lbl_status.setText("Error — check Providers Settings")
        QMessageBox.warning(self, "Agent Error", err)

    def _toggle_floating_orb(self) -> None:
        if self._mini_orb is None:
            self._mini_orb = FloatingMiniOrbWindow(self._load_pet_cfg())
            self._mini_orb.restore_requested.connect(self._restore_from_orb)
            self._mini_orb.quick_ask.connect(lambda q: self._send_prompt(override_text=q))
        self.hide()
        self._mini_orb.show()

    def _restore_from_orb(self) -> None:
        if self._mini_orb:
            self._mini_orb.hide()
        self.showNormal()
        self.raise_()

    def _ide_open(self) -> None:
        p = Path(os.path.expanduser(self.ide_path.text().strip()))
        if p.is_file():
            self.ide_editor.setPlainText(p.read_text(encoding="utf-8", errors="replace"))

    def _ide_save(self) -> None:
        p = Path(os.path.expanduser(self.ide_path.text().strip()))
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(self.ide_editor.toPlainText(), encoding="utf-8")

    def _browser_open(self) -> None:
        res = self.agent.tools.browser.action("open", url=self.br_url.text().strip())
        self.br_view.setPlainText(json.dumps(res, indent=2, ensure_ascii=False))

    def _save_note(self) -> None:
        self.agent.db.upsert_note(self.note_title.text().strip() or "Note", self.note_body.toPlainText())
        QMessageBox.information(self, "Notes", "Saved to JarvisOS database.")

    def closeEvent(self, event) -> None:  # noqa: N802
        self.terminal_widget.close_shell()
        super().closeEvent(event)
