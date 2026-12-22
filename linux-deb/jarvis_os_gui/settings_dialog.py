"""Complete Settings & Visual Provider Hub Dialog for JarvisOS (PyQt5)."""

from __future__ import annotations

import json
import shutil
import subprocess
import threading
import webbrowser
from typing import Any

from PyQt5.QtCore import Qt, pyqtSignal
from PyQt5.QtWidgets import (
    QCheckBox,
    QComboBox,
    QDialog,
    QFormLayout,
    QFrame,
    QHBoxLayout,
    QInputDialog,
    QLabel,
    QLineEdit,
    QListWidget,
    QListWidgetItem,
    QMessageBox,
    QPushButton,
    QScrollArea,
    QStackedWidget,
    QVBoxLayout,
    QWidget,
)

from jarvis_os_core.agent import JarvisAgent
from jarvis_os_core.brain_sync import export_backup_archive, sync_brain
from jarvis_os_core.config import BUILTIN_AGENTS, BUILTIN_THEMES, LANGUAGE_CATALOG, PET_PRESETS
from jarvis_os_core.oauth import (
    build_google_pkce_auth_url,
    poll_github_device_token,
    start_github_device_flow,
    wait_google_pkce_callback,
)


class ProviderCard(QFrame):
    """Visual provider card with brand badge, inline API key connect, OAuth button, Test & Load Models."""

    changed = pyqtSignal()

    def __init__(self, provider: dict[str, Any], agent: JarvisAgent, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self.provider = provider
        self.agent = agent
        pid = provider["id"]

        self.setFrameShape(QFrame.StyledPanel)
        self.setStyleSheet(
            "QFrame { background: #0c1426; border: 1px solid #1e293b; border-radius: 10px; padding: 6px; }"
            "QLabel { border: none; }"
        )
        root = QVBoxLayout(self)

        top = QHBoxLayout()
        badge = QLabel(provider.get("short", pid)[:2].upper())
        badge.setFixedSize(36, 36)
        badge.setAlignment(Qt.AlignCenter)
        badge.setStyleSheet(
            f"background: {provider.get('color', '#06b6d4')}; color: #fff; font-weight: bold; border-radius: 8px; font-size: 13px;"
        )

        info_col = QVBoxLayout()
        title = QLabel(f"<b>{provider['name']}</b>")
        keys = self.agent.vault.get_provider_keys(pid)
        has_oauth = bool(self.agent.vault.get_oauth_token(pid))
        status = "Connected" if (keys or has_oauth or provider.get("auth_type") == "local") else "Tap Connect"
        self.sub_lbl = QLabel(f"Auth: {provider.get('auth_type')} • Models: {len(provider.get('models', []))} • {status}")
        self.sub_lbl.setStyleSheet("color: #94a3b8; font-size: 11px;")
        info_col.addWidget(title)
        info_col.addWidget(self.sub_lbl)

        self.btn_connect = QPushButton("Connect")
        self.btn_test = QPushButton("Test Connection")
        self.btn_models = QPushButton("Load Models")
        self.btn_connect.clicked.connect(self._toggle_or_oauth)
        self.btn_test.clicked.connect(self._run_test)
        self.btn_models.clicked.connect(self._load_models)

        top.addWidget(badge)
        top.addLayout(info_col, 1)
        top.addWidget(self.btn_connect)
        top.addWidget(self.btn_test)
        top.addWidget(self.btn_models)
        root.addLayout(top)

        # Inline expandable panel directly inside the card (Zero page jump!)
        self.inline_panel = QWidget()
        self.inline_panel.setVisible(False)
        in_lay = QVBoxLayout(self.inline_panel)
        in_lay.setContentsMargins(42, 4, 4, 4)

        key_row = QHBoxLayout()
        self.key_input = QLineEdit()
        self.key_input.setEchoMode(QLineEdit.Password)
        self.key_input.setPlaceholderText("Paste API Key (multiple keys comma-separated supported)...")
        btn_save_key = QPushButton("Save Key")
        btn_save_key.clicked.connect(self._save_key)
        key_row.addWidget(self.key_input, 1)
        key_row.addWidget(btn_save_key)
        in_lay.addLayout(key_row)

        if provider.get("auth_type") in ("oauth", "api_key_or_oauth"):
            oauth_row = QHBoxLayout()
            self.client_id_input = QLineEdit()
            self.client_id_input.setPlaceholderText("OAuth Client ID (for Google PKCE or GitHub Device Flow)")
            btn_oauth = QPushButton("Sign In with OAuth Browser")
            btn_oauth.clicked.connect(self._start_oauth)
            oauth_row.addWidget(self.client_id_input, 1)
            oauth_row.addWidget(btn_oauth)
            in_lay.addLayout(oauth_row)

        root.addWidget(self.inline_panel)

    def _toggle_or_oauth(self) -> None:
        self.inline_panel.setVisible(not self.inline_panel.isVisible())

    def _save_key(self) -> None:
        raw = self.key_input.text().strip()
        if not raw:
            return
        keys = [k.strip() for k in raw.split(",") if k.strip()]
        pid = self.provider["id"]
        existing = self.agent.vault.get_provider_keys(pid)
        self.agent.vault.set_provider_keys(pid, existing + keys)
        self.key_input.clear()
        self.sub_lbl.setText(f"Saved {len(existing) + len(keys)} key(s) locally • Running model check...")
        self._load_models()
        self.changed.emit()

    @staticmethod
    def _open_external_browser(url: str) -> None:
        opened = webbrowser.open(url)
        if not opened:
            subprocess.Popen(["xdg-open", url], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def _start_oauth(self) -> None:
        pid = self.provider["id"]
        cid = self.client_id_input.text().strip()
        try:
            if pid == "github_oauth":
                res = start_github_device_flow(cid)
                self._open_external_browser(res["verification_uri"])
                threading.Thread(
                    target=lambda: (
                        poll_github_device_token(self.agent.vault, cid, res["device_code"]),
                        self.changed.emit(),
                    ),
                    daemon=True,
                ).start()
                QMessageBox.information(self, "GitHub OAuth", f"Code: {res['user_code']}\nOpened {res['verification_uri']} in your system browser.")
            else:
                res = build_google_pkce_auth_url(cid)
                self._open_external_browser(res["auth_url"])
                threading.Thread(
                    target=lambda: (
                        wait_google_pkce_callback(self.agent.vault, cid, res["code_verifier"], res["state"]),
                        self.changed.emit(),
                    ),
                    daemon=True,
                ).start()
                QMessageBox.information(self, "Google OAuth", "Opened Google Sign-In in your system browser. Waiting for callback...")
        except Exception as exc:
            QMessageBox.warning(self, "OAuth Error", str(exc))

    def _run_test(self) -> None:
        res = self.agent.client.test_connection(self.provider["id"])
        msg = f"OK ({res['latency_ms']}ms, {res['models_count']} models)" if res["ok"] else res["message"]
        self.sub_lbl.setText(f"Test: {msg}")
        self.changed.emit()

    def _load_models(self) -> None:
        res = self.agent.client.fetch_models(self.provider["id"])
        self.sub_lbl.setText(f"Models loaded ({res['source']}): {len(res['models'])} available")
        self.changed.emit()


class SettingsDialog(QDialog):
    """Searchable full Settings Hub covering Providers, Themes, Language, Pets, MCP, Memory, Bridge & Backups."""

    settings_updated = pyqtSignal()

    def __init__(self, agent: JarvisAgent, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self.agent = agent
        self.setWindowTitle("JarvisOS Settings — AntiGem Parity Hub")
        self.resize(900, 620)
        self.setStyleSheet(
            "QDialog { background: #050a18; color: #f8fafc; }"
            "QListWidget { background: #0a1224; border: 1px solid #1e293b; border-radius: 8px; }"
            "QLineEdit, QComboBox { background: #0f172a; color: #f8fafc; border: 1px solid #334155; padding: 6px; border-radius: 6px; }"
            "QPushButton { background: #1e293b; color: #e2e8f0; border: 1px solid #334155; padding: 6px 12px; border-radius: 6px; }"
            "QPushButton:hover { border-color: #22d3ee; }"
        )

        main = QHBoxLayout(self)
        left = QVBoxLayout()
        self.search_box = QLineEdit()
        self.search_box.setPlaceholderText("Search settings...")
        self.search_box.textChanged.connect(self._filter_cats)
        self.cat_list = QListWidget()
        self.categories = [
            "Providers & Auto-Switch",
            "Agents (Antigravity / Aider / OAuth)",
            "Platform Keys Vault",
            "Themes (44 Presets)",
            "Pets Studio (Mist / Goku)",
            "Language & Voice",
            "MCP Servers (Built-in + Custom)",
            "Memory Vault & Skills",
            "Where Agents Run (SSH / PC / ADB)",
            "Backups, Sync Brain & Diagnostics",
        ]
        for c in self.categories:
            self.cat_list.addItem(c)
        self.cat_list.currentRowChanged.connect(self._switch_page)
        left.addWidget(self.search_box)
        left.addWidget(self.cat_list, 1)

        self.stack = QStackedWidget()
        self._build_pages()
        self.cat_list.setCurrentRow(0)

        main.addLayout(left, 1)
        main.addWidget(self.stack, 3)

    def _filter_cats(self, text: str) -> None:
        q = text.lower().strip()
        for i in range(self.cat_list.count()):
            item = self.cat_list.item(i)
            item.setHidden(bool(q) and q not in item.text().lower())

    def _switch_page(self, idx: int) -> None:
        if 0 <= idx < self.stack.count():
            self.stack.setCurrentIndex(idx)

    def _build_pages(self) -> None:
        # 1. Providers & Auto-Switch
        p_scroll = QScrollArea()
        p_scroll.setWidgetResizable(True)
        p_wrap = QWidget()
        p_lay = QVBoxLayout(p_wrap)

        hdr = QHBoxLayout()
        self.chk_autoswitch = QCheckBox("Auto-Switch on 429/Quota")
        self.chk_autoswitch.setChecked(self.agent.db.get_setting("auto_switch_enabled", "1") == "1")
        self.chk_autoswitch.toggled.connect(lambda v: self.agent.db.set_setting("auto_switch_enabled", "1" if v else "0"))
        self.chk_diet = QCheckBox("Token-Diet Saver Mode")
        self.chk_diet.setChecked(self.agent.db.get_setting("token_diet_enabled", "1") == "1")
        self.chk_diet.toggled.connect(lambda v: self.agent.db.set_setting("token_diet_enabled", "1" if v else "0"))
        btn_probe = QPushButton("Probe & Remove Dead Models")
        btn_probe.clicked.connect(self._probe_and_prune)
        btn_add_custom = QPushButton("+ Add Custom Provider")
        btn_add_custom.clicked.connect(self._add_custom_provider_dialog)
        hdr.addWidget(self.chk_autoswitch)
        hdr.addWidget(self.chk_diet)
        hdr.addStretch(1)
        hdr.addWidget(btn_probe)
        hdr.addWidget(btn_add_custom)
        p_lay.addLayout(hdr)

        self.prov_search = QLineEdit()
        self.prov_search.setPlaceholderText("Search all 333+ pre-listed multi-providers or 10,365+ models (e.g. groq, xai, nvidia, claude, qwen)...")
        self.prov_search.textChanged.connect(self._reload_provider_cards)
        self.prov_stats_lbl = QLabel("")
        self.prov_stats_lbl.setStyleSheet("color: #67e8f9; font-size: 11px;")
        p_lay.addWidget(self.prov_search)
        p_lay.addWidget(self.prov_stats_lbl)

        self.prov_cards_lay = QVBoxLayout()
        self._reload_provider_cards()
        p_lay.addLayout(self.prov_cards_lay)
        p_lay.addStretch(1)
        p_scroll.setWidget(p_wrap)
        self.stack.addWidget(p_scroll)

        # 2. Agents & Account Switcher (Antigravity OAuth + 5h/7d Limits vs Open-Source Harnesses)
        ag_scroll = QScrollArea()
        ag_scroll.setWidgetResizable(True)
        ag_wrap = QWidget()
        ag_lay = QVBoxLayout(ag_wrap)
        cur_agent = self.agent.db.get_setting("active_agent", "antigravity")

        agy_st = self.agent.agy.get_status(False)
        agy_fr = QFrame()
        agy_fr.setFrameShape(QFrame.StyledPanel)
        agy_fr.setStyleSheet("QFrame { background: #0d162e; border: 1px solid #4f46e5; border-radius: 10px; padding: 8px; }")
        agy_v = QVBoxLayout(agy_fr)
        agy_email = agy_st.get("email") or "Not Signed In"
        h5, d7 = agy_st.get("five_hour_left"), agy_st.get("seven_day_left")
        lim_str = (
            f"5-Hour Limit: {h5}% ({agy_st.get('five_hour_reset', '')}) | 7-Day Limit: {d7}% ({agy_st.get('seven_day_reset', '')})"
            if (h5 is not None and d7 is not None) else (agy_st.get("error") or "Run `agy login` to track 5h/7d Google quota.")
        )
        agy_v.addWidget(QLabel(f"<b>Antigravity Native OAuth (agy {agy_st.get('version', 'not installed')})</b> — {agy_email}"))
        agy_lim_lbl = QLabel(lim_str)
        agy_lim_lbl.setWordWrap(True)
        agy_lim_lbl.setStyleSheet("color: #67e8f9; font-family: Monospace; font-size: 11px;")
        agy_v.addWidget(agy_lim_lbl)
        agy_btns = QHBoxLayout()
        btn_agy_ref = QPushButton("Refresh Limits")
        btn_agy_ref.clicked.connect(lambda: agy_lim_lbl.setText(self._refresh_agy_limits_sync()))
        btn_agy_login = QPushButton("Google Sign In (Browser)")
        btn_agy_login.clicked.connect(lambda: self._start_agy_browser_login(agy_lim_lbl))
        btn_agy_code = QPushButton("Submit Code / URL")
        btn_agy_code.clicked.connect(lambda: self._prompt_agy_code(agy_lim_lbl))
        btn_agy_snap = QPushButton("Save Active Account")
        btn_agy_snap.clicked.connect(lambda: agy_lim_lbl.setText(json.dumps(self.agent.agy.snapshot_account())))
        agy_btns.addWidget(btn_agy_ref)
        agy_btns.addWidget(btn_agy_login)
        agy_btns.addWidget(btn_agy_code)
        agy_btns.addWidget(btn_agy_snap)
        agy_v.addLayout(agy_btns)
        for acc in agy_st.get("accounts", []):
            ar = QHBoxLayout()
            ar.addWidget(QLabel(f"{acc.get('email', acc.get('name'))} ({acc.get('source', '')}) — {'Active' if acc.get('active') else 'Saved'}"))
            b_sw = QPushButton("Active" if acc.get("active") else "Switch Pool")
            b_sw.clicked.connect(lambda _=False, em=acc.get("email") or acc.get("id", ""): self._switch_agy_account(em, agy_lim_lbl))
            ar.addWidget(b_sw)
            agy_v.addLayout(ar)
        ag_lay.addWidget(agy_fr)

        ag_intro = QLabel("Antigravity uses Google OAuth + Hydrogen/Helium models with 5h/7d quotas. Aider, OpenCode, Claude Code, Codex & Gemini CLI are open-source harnesses powered by your BYOK API keys (333+ providers) or installed CLIs.")
        ag_intro.setWordWrap(True)
        ag_intro.setStyleSheet("color: #94a3b8; font-size: 12px;")
        ag_lay.addWidget(ag_intro)
        for ag in BUILTIN_AGENTS:
            fr = QFrame()
            fr.setFrameShape(QFrame.StyledPanel)
            fr.setStyleSheet("QFrame { background: #0c1426; border: 1px solid #1e293b; border-radius: 10px; padding: 6px; }")
            row = QHBoxLayout(fr)
            bdg = QLabel(ag.get("short", ag["name"]))
            bdg.setFixedSize(76, 36)
            bdg.setAlignment(Qt.AlignCenter)
            bdg.setStyleSheet(f"background: {ag['color']}; color: #fff; font-weight: bold; border-radius: 8px;")
            info = QVBoxLayout()
            cli_name = ag.get("cli", "")
            cli_ok = bool(cli_name and (shutil.which(cli_name) or (cli_name == "agy" and agy_st.get("installed"))))
            kind_lbl = "Google OAuth + Limits" if ag.get("kind") == "native_oauth" else f"Open-Source ({'CLI Ready' if cli_ok else 'BYOK API'})"
            info.addWidget(QLabel(f"<b>{ag['name']}</b> <span style='color:#67e8f9;font-size:11px'>[{kind_lbl}]</span>"))
            sub = QLabel(ag.get("tagline", ""))
            sub.setWordWrap(True)
            sub.setStyleSheet("color: #94a3b8; font-size: 11px;")
            info.addWidget(sub)
            btn_use = QPushButton("Active" if ag["id"] == cur_agent else "Activate")
            btn_use.clicked.connect(lambda _=False, aid=ag["id"]: self._activate_agent(aid))
            row.addWidget(bdg)
            row.addLayout(info, 1)
            row.addWidget(btn_use)
            if ag.get("auth_url"):
                btn_auth = QPushButton("Open Key / Login (Browser)")
                btn_auth.clicked.connect(lambda _=False, u=ag["auth_url"]: self._open_external_url(u))
                row.addWidget(btn_auth)
            ag_lay.addWidget(fr)
        acct_hdr = QLabel("<b>Saved Google / Provider Accounts (Quick Switcher)</b>")
        ag_lay.addWidget(acct_hdr)
        for ac in self.agent.db.list_saved_accounts():
            row_ac = QHBoxLayout()
            row_ac.addWidget(QLabel(f"{ac['email']} ({ac['plan_label']}) — {'Active' if ac['is_active'] else 'Saved'}"))
            btn_sw = QPushButton("Active" if ac["is_active"] else "Switch")
            btn_sw.clicked.connect(lambda _=False, aid=ac["id"]: self._switch_saved_account(aid))
            row_ac.addWidget(btn_sw)
            ag_lay.addLayout(row_ac)
        ag_lay.addStretch(1)
        ag_scroll.setWidget(ag_wrap)
        self.stack.addWidget(ag_scroll)

        # 3. Platform Keys Vault (Vercel, GitHub, Monetag, Unity Ads, itch.io, Google)
        plat_w = QWidget()
        plat_lay = QFormLayout(plat_w)
        self.plat_inputs: dict[str, QLineEdit] = {}
        for plat in ("github", "vercel", "monetag", "unity_levelplay", "applovin", "itchio", "google_search_console"):
            inp = QLineEdit()
            inp.setEchoMode(QLineEdit.Password)
            inp.setPlaceholderText(f"Paste {plat} token / API key...")
            self.plat_inputs[plat] = inp
            plat_lay.addRow(f"{plat.upper()} Token:", inp)
        btn_save_plats = QPushButton("Save Platform Tokens into Encrypted Vault")
        btn_save_plats.clicked.connect(self._save_platforms)
        plat_lay.addRow(btn_save_plats)
        self.stack.addWidget(plat_w)

        # 3. 44 Themes
        thm_w = QWidget()
        thm_lay = QVBoxLayout(thm_w)
        self.theme_list = QListWidget()
        for t in BUILTIN_THEMES:
            it = QListWidgetItem(f"{t['name']} ({t['mode']}) • Accent {t['accent']}")
            it.setData(Qt.UserRole, t["id"])
            self.theme_list.addItem(it)
        btn_apply_thm = QPushButton("Apply Selected Theme")
        btn_apply_thm.clicked.connect(self._apply_theme)
        thm_lay.addWidget(self.theme_list, 1)
        thm_lay.addWidget(btn_apply_thm)
        self.stack.addWidget(thm_w)

        # 4. Pets Studio (Goku / Custom Promptable)
        pet_w = QWidget()
        pet_lay = QFormLayout(pet_w)
        self.pet_combo = QComboBox()
        for pt in PET_PRESETS:
            self.pet_combo.addItem(pt["name"], pt["id"])
        self.pet_custom_prompt = QLineEdit()
        self.pet_custom_prompt.setPlaceholderText("e.g., Make Goku Ultra Instinct / Golden aura / Pink cyber cat...")
        btn_apply_pet = QPushButton("Apply / Spawn Pet")
        btn_apply_pet.clicked.connect(self._apply_pet)
        pet_lay.addRow("Preset Pet:", self.pet_combo)
        pet_lay.addRow("Custom Pet Prompt:", self.pet_custom_prompt)
        pet_lay.addRow(btn_apply_pet)
        self.stack.addWidget(pet_w)

        # 5. Language & Voice
        lang_w = QWidget()
        lang_lay = QFormLayout(lang_w)
        self.lang_combo = QComboBox()
        for code in LANGUAGE_CATALOG:
            self.lang_combo.addItem(code, code)
        btn_save_lang = QPushButton("Save Language Preference")
        btn_save_lang.clicked.connect(self._save_language)
        lang_lay.addRow("Reply Language:", self.lang_combo)
        lang_lay.addRow(btn_save_lang)
        self.stack.addWidget(lang_w)

        # 6. MCP Servers (Auth OAuth Cloud + Built-in + Custom HTTP/Stdio)
        mcp_scroll = QScrollArea()
        mcp_scroll.setWidgetResizable(True)
        mcp_wrap = QWidget()
        mcp_v = QVBoxLayout(mcp_wrap)
        mcp_hdr = QHBoxLayout()
        mcp_hdr.addWidget(QLabel("Built-in + Cloud OAuth MCP Servers (GitHub, Vercel, Stitch, Google, Figma, Supabase, Linear, Notion)"))
        btn_add_mcp = QPushButton("+ Add Custom MCP")
        btn_add_mcp.clicked.connect(self._add_custom_mcp_dialog)
        mcp_hdr.addStretch(1)
        mcp_hdr.addWidget(btn_add_mcp)
        mcp_v.addLayout(mcp_hdr)
        self.mcp_cards_lay = QVBoxLayout()
        self._reload_mcp_cards()
        mcp_v.addLayout(self.mcp_cards_lay)
        mcp_v.addStretch(1)
        mcp_scroll.setWidget(mcp_wrap)
        self.stack.addWidget(mcp_scroll)

        # 7. Memory Vault
        mem_w = QWidget()
        mem_lay = QVBoxLayout(mem_w)
        mem_list = QListWidget()
        for m in self.agent.db.list_memories():
            mem_list.addItem(f"[{m['scope']}/{m['mode']}] {m['title']}: {m['content'][:120]}")
        mem_lay.addWidget(mem_list, 1)
        self.stack.addWidget(mem_w)

        # 8. Where Agents Run (SSH / PC Connect / ADB)
        env_w = QWidget()
        env_lay = QFormLayout(env_w)
        self.ssh_in = QLineEdit(self.agent.db.get_setting("remote_ssh_host", ""))
        self.pc_in = QLineEdit(self.agent.db.get_setting("pc_bridge_url", ""))
        btn_env = QPushButton("Save Execution Endpoints")
        btn_env.clicked.connect(self._save_env)
        env_lay.addRow("Remote SSH Host:", self.ssh_in)
        env_lay.addRow("Connect-to-PC URL:", self.pc_in)
        env_lay.addRow(btn_env)
        self.stack.addWidget(env_w)

        # 9. Sync Brain, Backups & Diagnostics
        sync_w = QWidget()
        sync_lay = QVBoxLayout(sync_w)
        btn_sync = QPushButton("Sync My Brain, Skills, Projects & Local Tokens")
        btn_sync.clicked.connect(self._run_sync_brain)
        btn_bkp = QPushButton("Export Full Backup JSON")
        btn_bkp.clicked.connect(self._run_backup)
        self.diag_lbl = QLabel(f"SQLite DB: {self.agent.db.db_path}")
        self.diag_lbl.setWordWrap(True)
        sync_lay.addWidget(btn_sync)
        sync_lay.addWidget(btn_bkp)
        sync_lay.addWidget(self.diag_lbl)
        sync_lay.addStretch(1)
        self.stack.addWidget(sync_w)

    def _reload_mcp_cards(self) -> None:
        while self.mcp_cards_lay.count():
            it = self.mcp_cards_lay.takeAt(0)
            if it.widget():
                it.widget().deleteLater()
        for m in self.agent.db.list_mcp_servers():
            sid = m["id"]
            tok = (
                self.agent.vault.get_platform_secret(f"mcp:{sid}").get("token")
                or self.agent.vault.get_oauth_token(sid)
                or self.agent.vault.get_platform_secret(sid).get("token")
                or ""
            )
            fr = QFrame()
            fr.setFrameShape(QFrame.StyledPanel)
            fr.setStyleSheet("QFrame { background: #0c1426; border: 1px solid #1e293b; border-radius: 10px; padding: 6px; }")
            row = QHBoxLayout(fr)
            info = QVBoxLayout()
            auth_st = "Built-in" if m.get("auth_type") == "none" else ("Signed In" if tok else "Auth Needed")
            info.addWidget(QLabel(f"<b>{m['name']}</b> ({m.get('tools_count', 0)} tools | {auth_st})"))
            sub = QLabel(m.get("command_or_url", ""))
            sub.setStyleSheet("color: #94a3b8; font-size: 11px;")
            info.addWidget(sub)
            row.addLayout(info, 1)
            chk = QCheckBox("Enabled")
            chk.setChecked(bool(m.get("enabled")))
            chk.toggled.connect(lambda v, x=sid: self.agent.db.toggle_mcp_server(x, v))
            row.addWidget(chk)
            if m.get("oauth_url"):
                btn_o = QPushButton("OAuth (Browser)")
                btn_o.clicked.connect(lambda _=False, u=m["oauth_url"]: self._open_external_url(u))
                row.addWidget(btn_o)
            if m.get("transport") != "builtin":
                btn_tk = QPushButton("Token")
                btn_tk.clicked.connect(lambda _=False, x=sid, nm=m["name"]: self._set_mcp_token_dialog(x, nm))
                row.addWidget(btn_tk)
            self.mcp_cards_lay.addWidget(fr)

    def _set_mcp_token_dialog(self, sid: str, name: str) -> None:
        d = QDialog(self)
        d.setWindowTitle(f"MCP Token: {name}")
        form = QFormLayout(d)
        inp = QLineEdit()
        inp.setEchoMode(QLineEdit.Password)
        inp.setPlaceholderText("Paste OAuth / Bearer token...")
        btn = QPushButton("Save Token")
        form.addRow("Bearer Token:", inp)
        form.addRow(btn)

        def save() -> None:
            if inp.text().strip():
                self.agent.vault.set_platform_secret(f"mcp:{sid}", {"token": inp.text().strip()})
            d.accept()
            self._reload_mcp_cards()

        btn.clicked.connect(save)
        d.exec_()

    def _add_custom_mcp_dialog(self) -> None:
        d = QDialog(self)
        d.setWindowTitle("Add Custom MCP Server (HTTP or Stdio)")
        form = QFormLayout(d)
        in_name = QLineEdit()
        in_tr = QComboBox()
        in_tr.addItems(["http", "stdio"])
        in_ep = QLineEdit()
        in_ep.setPlaceholderText("https://mcp.example.com/mcp or `npx -y @modelcontextprotocol/server-filesystem`")
        in_auth = QLineEdit()
        in_auth.setPlaceholderText("Optional external OAuth URL")
        in_tok = QLineEdit()
        in_tok.setEchoMode(QLineEdit.Password)
        btn = QPushButton("Register MCP")
        form.addRow("Name:", in_name)
        form.addRow("Transport:", in_tr)
        form.addRow("URL / Command:", in_ep)
        form.addRow("OAuth URL:", in_auth)
        form.addRow("Bearer Token:", in_tok)
        form.addRow(btn)

        def save() -> None:
            if not in_name.text().strip() or not in_ep.text().strip():
                return
            sid = "mcp_" + in_name.text().strip().lower().replace(" ", "_")[:18]
            self.agent.db.register_mcp_server(
                sid, in_name.text().strip(), in_tr.currentText(), in_ep.text().strip(),
                env={"auth_type": "oauth_or_token", "oauth_url": in_auth.text().strip()},
            )
            if in_tok.text().strip():
                self.agent.vault.set_platform_secret(f"mcp:{sid}", {"token": in_tok.text().strip()})
            d.accept()
            self._reload_mcp_cards()

        btn.clicked.connect(save)
        d.exec_()

    def _probe_and_prune(self) -> None:
        res = self.agent.router.probe_and_prune_all()
        self._reload_provider_cards()
        self.settings_updated.emit()
        QMessageBox.information(
            self,
            "Auto-Prune Complete",
            f"Refreshed {res['refreshed_providers']} connected provider(s) and filtered {res['pruned']} non-working model(s).",
        )

    def _activate_agent(self, agent_id: str) -> None:
        self.agent.db.set_setting("active_agent", agent_id)
        self.settings_updated.emit()
        QMessageBox.information(self, "Agent Switched", f"Active agent mode set to: {agent_id}")

    def _switch_saved_account(self, account_id: str) -> None:
        ac = self.agent.db.switch_saved_account(account_id)
        if ac:
            self.agent.db.set_setting("account_username", ac["name"])
            self.settings_updated.emit()
            QMessageBox.information(self, "Account Switched", f"Now using account: {ac['email']}")

    def _open_external_url(self, url: str) -> None:
        try:
            webbrowser.open(url)
        except Exception:
            subprocess.Popen(["xdg-open", url], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def _refresh_agy_limits_sync(self) -> str:
        st = self.agent.agy.get_status(force_refresh=True)
        self.settings_updated.emit()
        if st.get("five_hour_left") is not None:
            return f"5-Hour Limit: {st['five_hour_left']}% ({st.get('five_hour_reset', '')}) | 7-Day Limit: {st['seven_day_left']}% ({st.get('seven_day_reset', '')})"
        return st.get("error") or ("Signed in as " + st.get("email", "unknown") if st.get("connected") else "Not signed in")

    def _start_agy_browser_login(self, lbl: QLabel) -> None:
        res = self.agent.agy.start_login(add_account=True)
        url = res.get("login_url", "")
        if url:
            self._open_external_url(url)
            lbl.setText("Opened Google Antigravity sign-in in browser — tap your account to auto-complete!")

            def _wait_loop() -> None:
                import time
                for _ in range(45):
                    time.sleep(1.5)
                    st = self.agent.agy.get_login_status()
                    if st.get("done"):
                        if st.get("ok"):
                            self.settings_updated.emit()
                        break

            threading.Thread(target=_wait_loop, daemon=True).start()
        else:
            lbl.setText(res.get("error") or "Unable to start agy login.")

    def _prompt_agy_code(self, lbl: QLabel) -> None:
        code, ok = QInputDialog.getText(self, "Antigravity OAuth Code", "Paste Google auth code or full localhost redirect URL:")
        if ok and code.strip():
            res = self.agent.agy.submit_login_code(code.strip())
            lbl.setText(res.get("output") or res.get("error") or "Submitted.")
            self.settings_updated.emit()

    def _switch_agy_account(self, email: str, lbl: QLabel) -> None:
        res = self.agent.agy.switch_account(email)
        lbl.setText(f"Switched active agy account -> {res.get('email', email)}" if res.get("ok") else (res.get("error") or "Switch failed"))
        self.settings_updated.emit()

    def _reload_provider_cards(self) -> None:
        while self.prov_cards_lay.count():
            item = self.prov_cards_lay.takeAt(0)
            if item.widget():
                item.widget().deleteLater()
        all_p = self.agent.db.list_providers()
        total_models = sum(len(p.get("models") or []) for p in all_p)
        q = self.prov_search.text().strip().lower() if hasattr(self, "prov_search") else ""
        if q:
            matched = [
                p for p in all_p
                if q in p["id"].lower()
                or q in p["name"].lower()
                or any(q in (m.get("id", "") + " " + m.get("name", "")).lower() for m in (p.get("models") or [])[:40])
            ]
        else:
            # Connected & flagship providers first, capped at 35 cards to keep 2GB RAM PCs crisp
            matched = sorted(
                all_p,
                key=lambda p: (
                    0 if (self.agent.vault.get_provider_keys(p["id"]) or self.agent.vault.get_oauth_token(p["id"])) else 1,
                    p.get("priority", 50),
                    p["name"].lower(),
                ),
            )
        if hasattr(self, "prov_stats_lbl"):
            shown = min(35, len(matched))
            self.prov_stats_lbl.setText(f"Pre-listed Catalog: {len(all_p)} Multi-Providers | {total_models:,} Models (showing {shown} matching)")
        for p in matched[:35]:
            card = ProviderCard(p, self.agent, self)
            card.changed.connect(self.settings_updated.emit)
            self.prov_cards_lay.addWidget(card)

    def _add_custom_provider_dialog(self) -> None:
        d = QDialog(self)
        d.setWindowTitle("Add Custom OpenAI / Anthropic / Gemini Provider")
        form = QFormLayout(d)
        in_name = QLineEdit()
        in_url = QLineEdit()
        in_url.setPlaceholderText("https://api.example.com/v1")
        in_proto = QComboBox()
        in_proto.addItems(["openai", "anthropic", "gemini"])
        in_model = QLineEdit("gpt-4o-mini")
        in_key = QLineEdit()
        in_key.setEchoMode(QLineEdit.Password)
        btn_ok = QPushButton("Add Provider")
        form.addRow("Provider Name:", in_name)
        form.addRow("Base URL:", in_url)
        form.addRow("Protocol:", in_proto)
        form.addRow("Default Model:", in_model)
        form.addRow("API Key (optional):", in_key)
        form.addRow(btn_ok)

        def save() -> None:
            if not in_name.text().strip() or not in_url.text().strip():
                return
            p = self.agent.db.add_custom_provider(in_name.text(), in_url.text(), in_proto.currentText(), in_model.text())
            if in_key.text().strip():
                self.agent.vault.add_provider_key(p["id"], in_key.text().strip())
            d.accept()
            self._reload_provider_cards()
            self.settings_updated.emit()

        btn_ok.clicked.connect(save)
        d.exec_()

    def _save_platforms(self) -> None:
        for plat, box in self.plat_inputs.items():
            val = box.text().strip()
            if val:
                self.agent.vault.set_platform_secret(plat, {"token": val})
                box.clear()
        QMessageBox.information(self, "Vault", "Platform tokens saved securely to local Vault.")

    def _apply_theme(self) -> None:
        item = self.theme_list.currentItem()
        if item:
            self.agent.db.set_setting("theme_id", item.data(Qt.UserRole))
            self.settings_updated.emit()

    def _apply_pet(self) -> None:
        pid = self.pet_combo.currentData()
        preset = dict(next((p for p in PET_PRESETS if p["id"] == pid), PET_PRESETS[1]))
        prompt = self.pet_custom_prompt.text().strip().lower()
        if "mist" in prompt or "ghost" in prompt:
            preset.update({"id": "mist", "name": "Mist", "hair": "mist", "color": "#e2e8f0", "aura": "#93c5fd"})
        elif "goku" in prompt:
            preset.update({"id": "goku_ui" if "ultra" in prompt else "goku", "name": "Goku", "hair": "spiky", "color": "#60a5fa" if "ultra" in prompt else "#f97316"})
        elif "cat" in prompt or "neko" in prompt:
            preset.update({"id": "cyber_cat", "name": "Cyber Neko", "hair": "ears", "color": "#a855f7"})
        preset["enabled"] = (preset["id"] != "none")
        self.agent.db.set_setting("active_pet", json.dumps(preset))
        self.settings_updated.emit()

    def _save_language(self) -> None:
        self.agent.db.set_setting("ai_reply_language", self.lang_combo.currentData())
        self.settings_updated.emit()

    def _save_env(self) -> None:
        self.agent.db.set_setting("remote_ssh_host", self.ssh_in.text().strip())
        self.agent.db.set_setting("pc_bridge_url", self.pc_in.text().strip())
        QMessageBox.information(self, "Saved", "Execution endpoints updated.")

    def _run_sync_brain(self) -> None:
        rep = sync_brain(self.agent.db, self.agent.vault, import_local_tokens=True)
        self.diag_lbl.setText(json.dumps(rep, indent=2))
        self.settings_updated.emit()

    def _run_backup(self) -> None:
        path = export_backup_archive(self.agent.db, self.agent.vault, self.agent.db.db_path.parent / "backups")
        self.diag_lbl.setText(f"Backup exported to: {path}")
