"""Canonical Zero-Amnesia SQLite Database for JarvisOS.

Stores provider-agnostic chat threads, messages, thoughts/tool timelines,
pre-edit file checkpoints, task resume checkpoints, global/project memory,
notes, cron schedules, custom providers, themes, MCP servers, and pets.
"""

from __future__ import annotations

import contextlib
import json
import re
import sqlite3
import time
import uuid
from pathlib import Path
from typing import Any, Iterator

from .config import BUILTIN_MCP_PACKS, BUILTIN_PROVIDERS, DB_PATH, load_full_mcp_catalog, load_full_provider_catalog


class JarvisDatabase:
    """Thread-safe SQLite store powering Zero-Amnesia model switching."""

    def __init__(self, db_path: Path | str | None = None) -> None:
        self.db_path = Path(db_path) if db_path else DB_PATH
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._init_schema()
        self._seed_defaults()

    @contextlib.contextmanager
    def _connect(self) -> Iterator[sqlite3.Connection]:
        conn = sqlite3.connect(str(self.db_path), timeout=30, check_same_thread=False)
        conn.row_factory = sqlite3.Row
        try:
            conn.execute("PRAGMA journal_mode=WAL")
            conn.execute("PRAGMA foreign_keys=ON")
            yield conn
            conn.commit()
        except Exception:
            conn.rollback()
            raise
        finally:
            conn.close()

    def _init_schema(self) -> None:
        with self._connect() as conn:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS threads (
                    id TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    project_name TEXT NOT NULL DEFAULT 'default',
                    backend_source TEXT NOT NULL DEFAULT 'jarvis_os',
                    active_provider TEXT NOT NULL DEFAULT 'gemini',
                    active_model TEXT NOT NULL DEFAULT 'gemini-flash-lite-latest',
                    created_at REAL NOT NULL,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS messages (
                    id TEXT PRIMARY KEY,
                    thread_id TEXT NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
                    role TEXT NOT NULL,
                    content TEXT NOT NULL,
                    thought_text TEXT NOT NULL DEFAULT '',
                    thought_ms INTEGER NOT NULL DEFAULT 0,
                    tool_calls_json TEXT NOT NULL DEFAULT '[]',
                    tool_results_json TEXT NOT NULL DEFAULT '[]',
                    edited_files_json TEXT NOT NULL DEFAULT '[]',
                    steps_json TEXT NOT NULL DEFAULT '[]',
                    provider_id TEXT NOT NULL DEFAULT '',
                    model_id TEXT NOT NULL DEFAULT '',
                    tokens_in INTEGER NOT NULL DEFAULT 0,
                    tokens_out INTEGER NOT NULL DEFAULT 0,
                    created_at REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_messages_thread ON messages(thread_id, created_at);

                CREATE TABLE IF NOT EXISTS task_checkpoints (
                    thread_id TEXT PRIMARY KEY REFERENCES threads(id) ON DELETE CASCADE,
                    goal TEXT NOT NULL DEFAULT '',
                    completed_steps_json TEXT NOT NULL DEFAULT '[]',
                    pending_step TEXT NOT NULL DEFAULT '',
                    modified_files_json TEXT NOT NULL DEFAULT '[]',
                    rolling_digest TEXT NOT NULL DEFAULT '',
                    working_dir TEXT NOT NULL DEFAULT '',
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS file_checkpoints (
                    id TEXT PRIMARY KEY,
                    thread_id TEXT NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
                    message_id TEXT NOT NULL,
                    file_path TEXT NOT NULL,
                    existed INTEGER NOT NULL,
                    previous_content TEXT NOT NULL DEFAULT '',
                    created_at REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_fcp_msg ON file_checkpoints(thread_id, message_id);

                CREATE TABLE IF NOT EXISTS memories (
                    id TEXT PRIMARY KEY,
                    scope TEXT NOT NULL DEFAULT 'global',
                    project_name TEXT NOT NULL DEFAULT '',
                    mode TEXT NOT NULL DEFAULT 'always',
                    title TEXT NOT NULL,
                    content TEXT NOT NULL,
                    created_at REAL NOT NULL,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS notes (
                    id TEXT PRIMARY KEY,
                    kind TEXT NOT NULL DEFAULT 'note',
                    title TEXT NOT NULL,
                    body TEXT NOT NULL DEFAULT '',
                    items_json TEXT NOT NULL DEFAULT '[]',
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS providers (
                    id TEXT PRIMARY KEY,
                    config_json TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    is_custom INTEGER NOT NULL DEFAULT 0,
                    priority INTEGER NOT NULL DEFAULT 50,
                    models_json TEXT NOT NULL DEFAULT '[]',
                    last_status TEXT NOT NULL DEFAULT 'unconfigured',
                    last_latency_ms INTEGER NOT NULL DEFAULT 0
                );

                CREATE TABLE IF NOT EXISTS mcp_servers (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    transport TEXT NOT NULL DEFAULT 'builtin',
                    command_or_url TEXT NOT NULL DEFAULT '',
                    env_json TEXT NOT NULL DEFAULT '{}',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    tools_count INTEGER NOT NULL DEFAULT 0
                );

                CREATE TABLE IF NOT EXISTS schedules (
                    id TEXT PRIMARY KEY,
                    prompt TEXT NOT NULL,
                    cron_expr TEXT NOT NULL DEFAULT '',
                    run_at REAL NOT NULL DEFAULT 0,
                    thread_id TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    last_run REAL NOT NULL DEFAULT 0
                );

                CREATE TABLE IF NOT EXISTS message_queue (
                    id TEXT PRIMARY KEY,
                    thread_id TEXT NOT NULL,
                    prompt TEXT NOT NULL,
                    attachments_json TEXT NOT NULL DEFAULT '[]',
                    position INTEGER NOT NULL DEFAULT 0,
                    created_at REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_mq_t ON message_queue(thread_id, position, created_at);

                CREATE TABLE IF NOT EXISTS saved_accounts (
                    id TEXT PRIMARY KEY,
                    provider TEXT NOT NULL DEFAULT 'google',
                    name TEXT NOT NULL DEFAULT '',
                    email TEXT NOT NULL DEFAULT '',
                    plan_label TEXT NOT NULL DEFAULT 'Standard',
                    secret_ref TEXT NOT NULL DEFAULT '',
                    is_active INTEGER NOT NULL DEFAULT 0,
                    last_used_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS skills (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    description TEXT NOT NULL DEFAULT '',
                    instructions TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS slash_commands (
                    cmd TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    prompt_template TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1
                );

                CREATE TABLE IF NOT EXISTS settings (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );

                CREATE TABLE IF NOT EXISTS social_queue (
                    id TEXT PRIMARY KEY,
                    batch_id TEXT NOT NULL DEFAULT '',
                    scheduled_date TEXT NOT NULL,
                    schedule_time TEXT NOT NULL DEFAULT '19:00',
                    platforms TEXT NOT NULL DEFAULT 'instagram,youtube',
                    title TEXT NOT NULL DEFAULT '',
                    caption TEXT NOT NULL DEFAULT '',
                    topic TEXT NOT NULL DEFAULT '',
                    source_ref TEXT NOT NULL DEFAULT '',
                    aspect INTEGER NOT NULL DEFAULT 0,
                    duration_sec INTEGER NOT NULL DEFAULT 16,
                    video_path TEXT NOT NULL DEFAULT '',
                    video_uri TEXT NOT NULL DEFAULT '',
                    thumb_uri TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'PENDING',
                    ig_status TEXT NOT NULL DEFAULT '',
                    yt_status TEXT NOT NULL DEFAULT '',
                    fb_status TEXT NOT NULL DEFAULT '',
                    last_error TEXT NOT NULL DEFAULT '',
                    retry_count INTEGER NOT NULL DEFAULT 0,
                    created_at REAL NOT NULL,
                    updated_at REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_sq_date ON social_queue(scheduled_date, status);
                """
            )
            for col_name, col_def in (
                ("fb_status", "TEXT NOT NULL DEFAULT ''"),
                ("last_error", "TEXT NOT NULL DEFAULT ''"),
                ("retry_count", "INTEGER NOT NULL DEFAULT 0"),
            ):
                try:
                    conn.execute(f"ALTER TABLE social_queue ADD COLUMN {col_name} {col_def}")
                except Exception:
                    pass

    def _seed_defaults(self) -> None:
        with self._connect() as conn:
            full_catalog = load_full_provider_catalog()
            prov_rows = []
            for p in full_catalog:
                mods = p.get("models") or p.get("fallback_models") or []
                cfg_slim = {k: v for k, v in p.items() if k != "models"}
                prov_rows.append((p["id"], json.dumps(cfg_slim), p.get("priority", 50), json.dumps(mods)))
            conn.executemany(
                """
                INSERT OR IGNORE INTO providers (id, config_json, enabled, is_custom, priority, models_json)
                VALUES (?, ?, 1, 0, ?, ?)
                """,
                prov_rows,
            )
            mcp_cat = load_full_mcp_catalog()
            curated_cnt = sum(1 for m in mcp_cat if m.get("curated"))
            target_sig = f"{len(mcp_cat)}:{curated_cnt}"
            sig_row = conn.execute("SELECT value FROM settings WHERE key = 'mcp_catalog_seed_sig'").fetchone()
            cur_mcp_cnt_row = conn.execute("SELECT COUNT(*) FROM mcp_servers").fetchone()
            if not sig_row or sig_row[0] != target_sig or int((cur_mcp_cnt_row or [0])[0]) < len(mcp_cat):
                mcp_rows = []
                for m in mcp_cat:
                    tr = m.get("transport", "builtin")
                    cmd_u = m.get("command_or_url") or f"builtin://{m['id']}"
                    meta = json.dumps({
                        "auth_type": m.get("auth_type", "none"),
                        "oauth_url": m.get("oauth_url", ""),
                        "category": m.get("category", "ai"),
                        "pricing_tier": m.get("pricing_tier", "free" if m.get("auth_type", "none") == "none" else "freemium"),
                        "description": m.get("description", m.get("name", "")),
                        "icon_url": m.get("icon_url", ""),
                        "curated": bool(m.get("curated", False)),
                    })
                    mcp_rows.append((m["id"], m["name"], tr, cmd_u, meta, 1 if m.get("enabled", True) else 0, int(m.get("tools_count", 0))))
                conn.executemany(
                    """
                    INSERT OR IGNORE INTO mcp_servers (id, name, transport, command_or_url, env_json, enabled, tools_count)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    mcp_rows,
                )
                curated_updates = [
                    (
                        m["name"],
                        m.get("command_or_url") or f"builtin://{m['id']}",
                        json.dumps({
                            "auth_type": m.get("auth_type", "none"),
                            "oauth_url": m.get("oauth_url", ""),
                            "category": m.get("category", "ai"),
                            "pricing_tier": m.get("pricing_tier", "free" if m.get("auth_type", "none") == "none" else "freemium"),
                            "description": m.get("description", m.get("name", "")),
                            "icon_url": m.get("icon_url", ""),
                            "curated": True,
                        }),
                        m["id"],
                    )
                    for m in mcp_cat if m.get("curated")
                ]
                if curated_updates:
                    conn.executemany(
                        "UPDATE mcp_servers SET name = ?, command_or_url = ?, env_json = ? WHERE id = ? AND command_or_url NOT LIKE 'http://127.0.0.1%'",
                        curated_updates,
                    )
                conn.execute(
                    "INSERT OR REPLACE INTO settings (key, value) VALUES ('mcp_catalog_seed_sig', ?)",
                    (target_sig,),
                )
            defaults = {
                "theme_id": "starry_night",
                "theme_mode": "dark",
                "language": "hinglish",
                "ai_reply_language": "hinglish",
                "token_diet_enabled": "1",
                "auto_switch_enabled": "1",
                "auto_capabilities": "1",
                "permission_mode": "auto_run",
                "banking_shield": "0",
                "active_pet": json.dumps({
                    "id": "goku",
                    "name": "Goku",
                    "color": "#f97316",
                    "aura": "#facc15",
                    "hair": "spiky",
                    "size": 76,
                    "enabled": True,
                }),
                "group_by_project": "0",
                "active_provider": "auto",
                "active_model": "auto",
                "active_agent": "antigravity",
                "thinking_level": "extra_high",
                "command_permission_mode": "auto_run",
                "cloud_agents_enabled": "1",
                "voice_calls_floating": "0",
                "stem_diagrams_enabled": "1",
                "jarvis_voice_enabled": "1",
                "checkpoints_enabled": "1",
                "google_oauth_client_id": "",
                "github_oauth_client_id": "",
                "dead_models": "{}",
                "remote_ssh_host": "",
                "pc_bridge_url": "",
                "adb_mode": "wireless",
                "data_loss_guard": "1",
            }
            for k, v in defaults.items():
                conn.execute("INSERT OR IGNORE INTO settings (key, value) VALUES (?, ?)", (k, v))
            builtin_cmds = [
                ("/aider", "Aider Coding Loop", "Inspect repo files with list_files/grep_search, apply surgical edit_file changes, and run tests via run_command: "),
                ("/search", "Deep Web Search", "Use search_web and fetch_url to research thoroughly and cite verified URLs: "),
                ("/term", "Run Shell Command", "Execute in terminal via run_command and show raw command output cleanly: "),
                ("/doctor", "System Diagnostics", "Inspect environment binaries, storage permissions, Python/Git availability, and bridge health cleanly."),
                ("/plan", "Architectural Plan", "Break this goal into concrete dependency-ordered steps before editing files: "),
            ]
            for cmd, title, tmpl in builtin_cmds:
                conn.execute(
                    "INSERT OR IGNORE INTO slash_commands (cmd, title, prompt_template, enabled) VALUES (?, ?, ?, 1)",
                    (cmd, title, tmpl),
                )
            _seed_now = time.time()
            builtin_skills = [
                ("superpowers-plan-verify", "Plan-Execute-Verify (obra/superpowers)", "Inspect before editing, execute multi-step plans end-to-end without stopping early, and verify builds/tests after final edits.", "Always read targeted file ranges first, edit cleanly without duplicating logic, and run unit tests or build commands after final changes.", _seed_now),
                ("openmontage-video-director", "Viral Video Director (OpenMontage + remotion-skills)", "Craft high-retention 4-beat storyboards, rich scene visuals, and timed captions instead of generic placeholder clips.", "When generating videos or analyzing YouTube links, design a 4-beat narrative arc (Hook, Twist, Proof, Payoff) with specific camera and lighting prompts.", _seed_now),
                ("droidrun-ui-operator", "Android Screen Operator (droidrun)", "Resilient step-by-step UI automation using accessibility inspection, scrolling, waiting, and goal verification.", "For multi-step phone tasks, inspect UI hierarchy before tapping, handle account switches/search bars step by step, and confirm completion.", _seed_now),
                ("web-clone-architect", "Site & App Clone Architect (addyosmani + SkillsLLM)", "Reverse-engineer URLs, hex palettes, headings, nav flows, and interactive widgets to clone/build original web apps.", "When a user drops a URL or short snippet and says 'iski tarah bana', extract layout, colors, headings, and core interactive workflows cleanly.", _seed_now),
            ]
            for sid, sname, sdesc, sinst, ts in builtin_skills:
                conn.execute(
                    "INSERT OR IGNORE INTO skills (id, name, description, instructions, enabled, updated_at) VALUES (?, ?, ?, ?, 1, ?)",
                    (sid, sname, sdesc, sinst, ts),
                )

    # --- Settings ---
    def get_setting(self, key: str, default: str = "") -> str:
        with self._connect() as conn:
            row = conn.execute("SELECT value FROM settings WHERE key = ?", (key,)).fetchone()
            return row["value"] if row else default

    def set_setting(self, key: str, value: Any) -> None:
        raw = value if isinstance(value, str) else json.dumps(value)
        with self._connect() as conn:
            conn.execute("INSERT OR REPLACE INTO settings (key, value) VALUES (?, ?)", (key, raw))

    def get_all_settings(self) -> dict[str, str]:
        with self._connect() as conn:
            return {r["key"]: r["value"] for r in conn.execute("SELECT key, value FROM settings")}

    # --- Threads & Canonical Messages ---
    def create_thread(
        self,
        title: str = "New Chat",
        project_name: str = "default",
        backend_source: str = "jarvis_os",
        provider: str | None = None,
        model: str | None = None,
        thread_id: str | None = None,
    ) -> dict[str, Any]:
        now = time.time()
        tid = thread_id or uuid.uuid4().hex[:16]
        prov = provider or self.get_setting("active_provider", "gemini")
        mod = model or self.get_setting("active_model", "gemini-flash-lite-latest")
        with self._connect() as conn:
            conn.execute(
                """
                INSERT INTO threads (id, title, project_name, backend_source, active_provider, active_model, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (tid, title, project_name, backend_source, prov, mod, now, now),
            )
            conn.execute(
                "INSERT OR IGNORE INTO task_checkpoints (thread_id, updated_at) VALUES (?, ?)",
                (tid, now),
            )
        return self.get_thread(tid)  # type: ignore[return-value]

    def get_thread(self, thread_id: str) -> dict[str, Any] | None:
        with self._connect() as conn:
            row = conn.execute("SELECT * FROM threads WHERE id = ?", (thread_id,)).fetchone()
            return dict(row) if row else None

    def fork_thread(self, src_thread_id: str, title_suffix: str = " (Fork)") -> dict[str, Any]:
        """Duplicate a thread and its canonical message timeline for branching exploration."""
        src = self.get_thread(src_thread_id)
        if not src:
            return self.create_thread("Forked Chat")
        new_tid = uuid.uuid4().hex[:16]
        now = time.time()
        new_title = f"{src.get('title', 'Chat')}{title_suffix}"[:80]
        with self._connect() as conn:
            conn.execute(
                """
                INSERT INTO threads (id, title, project_name, backend_source, active_provider, active_model, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    new_tid,
                    new_title,
                    src.get("project_name", "default"),
                    src.get("backend_source", "jarvis_os"),
                    src.get("active_provider", "auto"),
                    src.get("active_model", "auto"),
                    now,
                    now,
                ),
            )
            conn.execute("INSERT OR IGNORE INTO task_checkpoints (thread_id, updated_at) VALUES (?, ?)", (new_tid, now))
            rows = conn.execute(
                "SELECT * FROM messages WHERE thread_id = ? ORDER BY created_at ASC",
                (src_thread_id,),
            ).fetchall()
            for idx, r in enumerate(rows):
                conn.execute(
                    """
                    INSERT INTO messages (
                        id, thread_id, role, content, thought_text, thought_ms,
                        tool_calls_json, tool_results_json, edited_files_json, steps_json,
                        provider_id, model_id, tokens_in, tokens_out, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        uuid.uuid4().hex[:16],
                        new_tid,
                        r["role"],
                        r["content"],
                        r["thought_text"],
                        r["thought_ms"],
                        r["tool_calls_json"],
                        r["tool_results_json"],
                        r["edited_files_json"],
                        r["steps_json"],
                        r["provider_id"],
                        r["model_id"],
                        r["tokens_in"],
                        r["tokens_out"],
                        float(r["created_at"] or now) + idx * 1e-6,
                    ),
                )
        return self.get_thread(new_tid) or {}

    def list_threads(self, query: str = "", project: str = "") -> list[dict[str, Any]]:
        sql = "SELECT * FROM threads WHERE 1=1"
        params: list[Any] = []
        if query:
            sql += " AND (title LIKE ? OR project_name LIKE ? OR backend_source LIKE ?)"
            q = f"%{query}%"
            params.extend([q, q, q])
        if project:
            sql += " AND project_name = ?"
            params.append(project)
        sql += " ORDER BY updated_at DESC LIMIT 200"
        with self._connect() as conn:
            return [dict(r) for r in conn.execute(sql, params)]

    def switch_thread_model(self, thread_id: str, provider: str, model: str) -> None:
        """Persist new active provider/model on a thread while pinning active goal checkpoint."""
        now = time.time()
        with self._connect() as conn:
            conn.execute(
                "UPDATE threads SET active_provider = ?, active_model = ?, updated_at = ? WHERE id = ?",
                (provider, model, now, thread_id),
            )
        cur = self.get_task_checkpoint(thread_id)
        goal = cur.get("goal", "")
        if not goal:
            with self._connect() as conn:
                r = conn.execute(
                    "SELECT content FROM messages WHERE thread_id = ? AND role = 'user' ORDER BY created_at ASC LIMIT 1",
                    (thread_id,),
                ).fetchone()
                if r:
                    goal = str(r["content"])[:260]
        self.save_task_checkpoint(
            thread_id,
            goal=goal,
            pending_step=f"Switched cleanly to {provider}/{model} — stay strictly on active goal",
        )
        self.set_setting("active_provider", provider)
        self.set_setting("active_model", model)

    def add_message(
        self,
        thread_id: str,
        role: str,
        content: str,
        thought_text: str = "",
        thought_ms: int = 0,
        tool_calls: list[dict[str, Any]] | None = None,
        tool_results: list[dict[str, Any]] | None = None,
        edited_files: list[str] | None = None,
        steps: list[dict[str, Any]] | None = None,
        provider_id: str = "",
        model_id: str = "",
        tokens_in: int = 0,
        tokens_out: int = 0,
        message_id: str | None = None,
    ) -> dict[str, Any]:
        now = time.time()
        mid = message_id or uuid.uuid4().hex[:16]
        with self._connect() as conn:
            conn.execute(
                """
                INSERT INTO messages (
                    id, thread_id, role, content, thought_text, thought_ms,
                    tool_calls_json, tool_results_json, edited_files_json, steps_json,
                    provider_id, model_id, tokens_in, tokens_out, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    mid,
                    thread_id,
                    role,
                    content,
                    thought_text,
                    thought_ms,
                    json.dumps(tool_calls or []),
                    json.dumps(tool_results or []),
                    json.dumps(edited_files or []),
                    json.dumps(steps or []),
                    provider_id,
                    model_id,
                    tokens_in,
                    tokens_out,
                    now,
                ),
            )
            conn.execute("UPDATE threads SET updated_at = ? WHERE id = ?", (now, thread_id))
            if role == "user":
                # Auto-title new thread from first prompt
                trow = conn.execute("SELECT title FROM threads WHERE id = ?", (thread_id,)).fetchone()
                if trow and trow["title"] == "New Chat":
                    clean_title = content.strip().splitlines()[0][:56] or "Chat"
                    conn.execute("UPDATE threads SET title = ? WHERE id = ?", (clean_title, thread_id))
        return {
            "id": mid,
            "thread_id": thread_id,
            "role": role,
            "content": content,
            "thought_text": thought_text,
            "thought_ms": thought_ms,
            "tool_calls": tool_calls or [],
            "tool_results": tool_results or [],
            "edited_files": edited_files or [],
            "steps": steps or [],
            "provider_id": provider_id,
            "model_id": model_id,
            "tokens_in": tokens_in,
            "tokens_out": tokens_out,
            "created_at": now,
        }

    def get_messages(self, thread_id: str) -> list[dict[str, Any]]:
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT * FROM messages WHERE thread_id = ? ORDER BY created_at ASC",
                (thread_id,),
            ).fetchall()
        out: list[dict[str, Any]] = []
        for r in rows:
            d = dict(r)
            d["tool_calls"] = json.loads(d.pop("tool_calls_json", "[]"))
            d["tool_results"] = json.loads(d.pop("tool_results_json", "[]"))
            d["edited_files"] = json.loads(d.pop("edited_files_json", "[]"))
            d["steps"] = json.loads(d.pop("steps_json", "[]"))
            out.append(d)
        return out

    # --- Task & File Checkpoints ---
    def get_task_checkpoint(self, thread_id: str) -> dict[str, Any]:
        with self._connect() as conn:
            row = conn.execute("SELECT * FROM task_checkpoints WHERE thread_id = ?", (thread_id,)).fetchone()
        if not row:
            return {"thread_id": thread_id, "goal": "", "completed_steps": [], "pending_step": "", "modified_files": [], "rolling_digest": "", "working_dir": ""}
        d = dict(row)
        d["completed_steps"] = json.loads(d.pop("completed_steps_json", "[]"))
        d["modified_files"] = json.loads(d.pop("modified_files_json", "[]"))
        return d

    def save_task_checkpoint(
        self,
        thread_id: str,
        goal: str | None = None,
        completed_steps: list[str] | None = None,
        pending_step: str | None = None,
        modified_files: list[str] | None = None,
        rolling_digest: str | None = None,
        working_dir: str | None = None,
    ) -> None:
        cur = self.get_task_checkpoint(thread_id)
        now = time.time()
        with self._connect() as conn:
            conn.execute(
                """
                INSERT OR REPLACE INTO task_checkpoints (
                    thread_id, goal, completed_steps_json, pending_step,
                    modified_files_json, rolling_digest, working_dir, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    thread_id,
                    cur["goal"] if goal is None else goal,
                    json.dumps(cur["completed_steps"] if completed_steps is None else completed_steps),
                    cur["pending_step"] if pending_step is None else pending_step,
                    json.dumps(cur["modified_files"] if modified_files is None else modified_files),
                    cur["rolling_digest"] if rolling_digest is None else rolling_digest,
                    cur["working_dir"] if working_dir is None else working_dir,
                    now,
                ),
            )

    def record_file_checkpoint(self, thread_id: str, message_id: str, file_path: str) -> None:
        if not thread_id:
            return
        p = Path(file_path)
        existed = 1 if p.exists() else 0
        prev = p.read_text(encoding="utf-8", errors="replace") if existed and p.is_file() else ""
        with self._connect() as conn:
            if not conn.execute("SELECT 1 FROM threads WHERE id = ?", (thread_id,)).fetchone():
                return
            # Keep only earliest snapshot per (message_id, file_path) so turn rollback returns to exact pre-turn state
            existing = conn.execute(
                "SELECT id FROM file_checkpoints WHERE thread_id = ? AND message_id = ? AND file_path = ?",
                (thread_id, message_id, str(p)),
            ).fetchone()
            if existing:
                return
            conn.execute(
                """
                INSERT INTO file_checkpoints (id, thread_id, message_id, file_path, existed, previous_content, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                (uuid.uuid4().hex[:16], thread_id, message_id, str(p), existed, prev, time.time()),
            )

    def restore_file_checkpoint(self, thread_id: str, message_id: str) -> list[str]:
        restored: list[str] = []
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT * FROM file_checkpoints WHERE thread_id = ? AND message_id = ?",
                (thread_id, message_id),
            ).fetchall()
        for r in rows:
            target = Path(r["file_path"])
            if r["existed"]:
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(r["previous_content"], encoding="utf-8")
            elif target.exists():
                target.unlink()
            restored.append(str(target))
        return restored

    def list_recent_checkpoints(self, limit: int = 25) -> list[dict[str, Any]]:
        """List recent pre-edit file checkpoints across threads."""
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT id, thread_id, message_id, file_path, existed, created_at FROM file_checkpoints ORDER BY created_at DESC LIMIT ?",
                (max(1, int(limit or 25)),),
            ).fetchall()
        return [dict(r) for r in rows]

    # --- Memories & Notes ---
    def save_memory(
        self,
        title: str,
        content: str,
        scope: str = "global",
        project_name: str = "",
        mode: str = "always",
    ) -> str:
        now = time.time()
        with self._connect() as conn:
            row = conn.execute(
                "SELECT id FROM memories WHERE title = ? AND scope = ? AND project_name = ?",
                (title, scope, project_name),
            ).fetchone()
            mid = row["id"] if row else uuid.uuid4().hex[:12]
            conn.execute(
                """
                INSERT OR REPLACE INTO memories (id, scope, project_name, mode, title, content, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (mid, scope, project_name, mode, title, content, now, now),
            )
        return mid

    def search_memories(self, query: str, limit: int = 50) -> list[dict[str, Any]]:
        q = (query or "").strip()
        if not q:
            return self.list_memories()
        like = f"%{q}%"
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT * FROM memories WHERE title LIKE ? OR content LIKE ? OR scope LIKE ? ORDER BY updated_at DESC LIMIT ?",
                (like, like, like, max(1, limit)),
            ).fetchall()
            return [dict(r) for r in rows]

    def delete_memory(self, memory_id: str) -> None:
        with self._connect() as conn:
            conn.execute("DELETE FROM memories WHERE id = ?", (memory_id,))

    def list_recent_digests(self, exclude_thread_id: str = "", limit: int = 6) -> list[dict[str, Any]]:
        with self._connect() as conn:
            rows = conn.execute(
                """
                SELECT t.id, t.title, t.project_name, tc.goal, tc.rolling_digest, tc.pending_step
                FROM threads t
                LEFT JOIN task_checkpoints tc ON t.id = tc.thread_id
                WHERE t.id != ?
                ORDER BY t.updated_at DESC
                LIMIT ?
                """,
                (exclude_thread_id, max(1, limit)),
            ).fetchall()
            return [dict(r) for r in rows]

    def list_memories(self, project_name: str = "") -> list[dict[str, Any]]:
        with self._connect() as conn:
            if project_name:
                rows = conn.execute(
                    "SELECT * FROM memories WHERE scope = 'global' OR project_name = ? ORDER BY updated_at DESC",
                    (project_name,),
                ).fetchall()
            else:
                rows = conn.execute("SELECT * FROM memories ORDER BY updated_at DESC").fetchall()
            return [dict(r) for r in rows]

    def upsert_note(
        self,
        title: str,
        body: str = "",
        kind: str = "note",
        items: list[dict[str, Any]] | None = None,
        note_id: str | None = None,
    ) -> dict[str, Any]:
        nid = note_id or uuid.uuid4().hex[:12]
        now = time.time()
        with self._connect() as conn:
            conn.execute(
                "INSERT OR REPLACE INTO notes (id, kind, title, body, items_json, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                (nid, kind, title, body, json.dumps(items or []), now),
            )
        return {"id": nid, "kind": kind, "title": title, "body": body, "items": items or [], "updated_at": now}

    def list_notes(self) -> list[dict[str, Any]]:
        with self._connect() as conn:
            rows = conn.execute("SELECT * FROM notes ORDER BY updated_at DESC").fetchall()
        out = []
        for r in rows:
            d = dict(r)
            d["items"] = json.loads(d.pop("items_json", "[]"))
            out.append(d)
        return out

    def get_deleted_provider_ids(self) -> set[str]:
        try:
            raw = json.loads(self.get_setting("deleted_providers_json", "[]") or "[]")
            return {str(x).strip() for x in raw if str(x).strip()}
        except Exception:
            return set()

    def set_provider_deleted(self, provider_id: str, deleted: bool) -> None:
        pid = (provider_id or "").strip()
        if not pid:
            return
        cur = self.get_deleted_provider_ids()
        if deleted:
            cur.add(pid)
        else:
            cur.discard(pid)
        self.set_setting("deleted_providers_json", json.dumps(sorted(cur)))

    # --- Providers & MCP ---
    def list_providers(self, include_deleted: bool = False) -> list[dict[str, Any]]:
        deleted_ids = set() if include_deleted else self.get_deleted_provider_ids()
        with self._connect() as conn:
            rows = conn.execute("SELECT * FROM providers ORDER BY priority ASC, id ASC").fetchall()
        out = []
        for r in rows:
            cfg = json.loads(r["config_json"])
            if cfg.get("id") in deleted_ids:
                continue
            cfg["enabled"] = bool(r["enabled"])
            cfg["is_custom"] = bool(r["is_custom"])
            cfg["priority"] = r["priority"]
            cfg["models"] = json.loads(r["models_json"] or "[]")
            cfg["last_status"] = r["last_status"]
            cfg["last_latency_ms"] = r["last_latency_ms"]
            out.append(cfg)
        return out

    def get_provider(self, provider_id: str) -> dict[str, Any] | None:
        with self._connect() as conn:
            r = conn.execute("SELECT * FROM providers WHERE id = ?", (provider_id,)).fetchone()
        if not r:
            return None
        cfg = json.loads(r["config_json"])
        cfg["enabled"] = bool(r["enabled"])
        cfg["is_custom"] = bool(r["is_custom"])
        cfg["priority"] = r["priority"]
        cfg["models"] = json.loads(r["models_json"] or "[]")
        cfg["last_status"] = r["last_status"]
        cfg["last_latency_ms"] = r["last_latency_ms"]
        return cfg

    def search_catalog(self, query: str = "", limit: int = 120) -> dict[str, Any]:
        """Fast search across all pre-listed multi-providers and models."""
        q = query.strip().lower()
        lim = max(10, min(400, int(limit or 120)))
        all_p = self.list_providers()
        matched_provs = []
        matched_models = []
        total_models = 0
        for p in all_p:
            mods = p.get("models") or []
            total_models += len(mods)
            if not q or q in p["name"].lower() or q in p["id"].lower():
                if len(matched_provs) < lim:
                    matched_provs.append({**p, "models": mods[:12], "models_count": len(mods)})
            for m in mods:
                if len(matched_models) >= lim:
                    continue
                mid = m.get("id", "")
                mname = m.get("name", "")
                if not q or q in mid.lower() or q in mname.lower() or q in p["name"].lower():
                    matched_models.append({
                        "provider_id": p["id"],
                        "provider_name": p["name"],
                        "model_id": mid,
                        "model_name": mname or mid,
                        "context": m.get("context", 65536),
                    })
        return {
            "total_providers": len(all_p),
            "total_models": total_models,
            "providers": matched_provs,
            "models": matched_models,
        }

    def add_custom_provider(
        self,
        name: str,
        base_url: str,
        protocol: str = "openai",
        default_model: str = "gpt-4o-mini",
        color: str = "#06b6d4",
        provider_id: str | None = None,
    ) -> dict[str, Any]:
        pid = provider_id or ("custom_" + uuid.uuid4().hex[:8])
        clean_base = base_url.rstrip("/")
        cfg = {
            "id": pid,
            "name": name.strip() or pid,
            "short": (name.strip() or pid)[:14],
            "color": color,
            "logo": "custom",
            "protocol": protocol,
            "auth_type": "api_key",
            "base_url": clean_base,
            "models_url": f"{clean_base}/models",
            "default_model": default_model,
            "fallback_models": [{"id": default_model, "name": default_model, "context": 65536, "tools": True, "vision": False, "tier": "fast"}],
            "priority": 40,
        }
        with self._connect() as conn:
            conn.execute(
                "INSERT OR REPLACE INTO providers (id, config_json, enabled, is_custom, priority, models_json) VALUES (?, ?, 1, 1, 40, ?)",
                (pid, json.dumps(cfg), json.dumps(cfg["fallback_models"])),
            )
        return self.get_provider(pid)  # type: ignore[return-value]

    def delete_provider(self, provider_id: str) -> dict[str, Any]:
        pid = (provider_id or "").strip()
        if not pid:
            return {"ok": False, "error": "Empty provider_id"}
        with self._connect() as conn:
            if pid.startswith("custom_"):
                conn.execute("DELETE FROM providers WHERE id = ?", (pid,))
            else:
                conn.execute("UPDATE providers SET enabled = 0, last_status = 'deleted' WHERE id = ?", (pid,))
            conn.execute("UPDATE threads SET active_provider = 'auto', active_model = 'auto' WHERE active_provider = ?", (pid,))
        if not pid.startswith("custom_"):
            self.set_provider_deleted(pid, True)
        if self.get_setting("active_provider", "") == pid:
            self.set_setting("active_provider", "auto")
            self.set_setting("active_model", "auto")
        return {"ok": True, "deleted": pid}

    def get_dead_models(self, provider_id: str) -> set[str]:
        try:
            raw = json.loads(self.get_setting("dead_models", "{}"))
            return set(raw.get(provider_id, []))
        except Exception:
            return set()

    def prune_dead_model(self, provider_id: str, model_id: str, reason: str = "") -> bool:
        """Permanently remove a failing/dead model from active selection & cascade."""
        if not provider_id or not model_id or model_id == "auto":
            return False
        try:
            dead_map = json.loads(self.get_setting("dead_models", "{}"))
        except Exception:
            dead_map = {}
        plist = list(dead_map.get(provider_id, []))
        if model_id not in plist:
            plist.append(model_id)
        dead_map[provider_id] = plist
        self.set_setting("dead_models", dead_map)

        prov = self.get_provider(provider_id)
        if not prov:
            return False
        old_models = prov.get("models", [])
        new_models = [m for m in old_models if m.get("id") != model_id]
        if len(new_models) != len(old_models):
            self.update_provider_models_status(provider_id, models=new_models)
            return True
        return False

    def clear_dead_models(self, provider_id: str = "") -> None:
        if not provider_id:
            self.set_setting("dead_models", {})
            return
        try:
            dead_map = json.loads(self.get_setting("dead_models", "{}"))
            dead_map.pop(provider_id, None)
            self.set_setting("dead_models", dead_map)
        except Exception:
            pass

    def update_provider_models_status(
        self,
        provider_id: str,
        models: list[dict[str, Any]] | None = None,
        status: str | None = None,
        latency_ms: int | None = None,
    ) -> None:
        with self._connect() as conn:
            if models is not None:
                conn.execute("UPDATE providers SET models_json = ? WHERE id = ?", (json.dumps(models), provider_id))
            if status is not None:
                conn.execute(
                    "UPDATE providers SET last_status = ?, last_latency_ms = ? WHERE id = ?",
                    (status, latency_ms or 0, provider_id),
                )

    def list_mcp_servers(self) -> list[dict[str, Any]]:
        with self._connect() as conn:
            rows = conn.execute("SELECT * FROM mcp_servers ORDER BY enabled DESC, transport ASC, id ASC").fetchall()
        out = []
        for r in rows:
            d = dict(r)
            try:
                env = json.loads(d.get("env_json") or "{}")
            except Exception:
                env = {}
            d["auth_type"] = env.get("auth_type", "oauth_or_token" if d.get("transport") == "http" else "none")
            d["oauth_url"] = env.get("oauth_url", "")
            d["category"] = env.get("category", "builtin" if d.get("transport") == "builtin" else "ai")
            d["pricing_tier"] = env.get("pricing_tier", "free" if d["auth_type"] == "none" else "freemium")
            d["description"] = env.get("description", d.get("name", ""))
            d["icon_url"] = env.get("icon_url", "")
            d["curated"] = bool(env.get("curated", False))
            out.append(d)
        return out

    def toggle_mcp_server(self, server_id: str, enabled: bool) -> None:
        with self._connect() as conn:
            conn.execute("UPDATE mcp_servers SET enabled = ? WHERE id = ?", (1 if enabled else 0, server_id))

    def update_mcp_tools_count(self, server_id: str, count: int) -> None:
        with self._connect() as conn:
            conn.execute("UPDATE mcp_servers SET tools_count = ? WHERE id = ?", (int(count), server_id))

    def register_mcp_server(
        self,
        server_id: str,
        name: str,
        transport: str,
        command_or_url: str,
        env: dict[str, Any] | None = None,
        enabled: bool = True,
        allow_unique: bool = False,
    ) -> str:
        sid = str(server_id or f"mcp_{int(time.time())}").strip()
        with self._connect() as conn:
            if allow_unique:
                base = sid
                n = 2
                while conn.execute("SELECT 1 FROM mcp_servers WHERE id = ?", (sid,)).fetchone():
                    sid = f"{base}_{n}"
                    n += 1
            conn.execute(
                """
                INSERT OR REPLACE INTO mcp_servers (id, name, transport, command_or_url, env_json, enabled, tools_count)
                VALUES (?, ?, ?, ?, ?, ?, 0)
                """,
                (sid, name, transport, command_or_url, json.dumps(env or {}), 1 if enabled else 0),
            )
        return sid

    def clone_mcp_server(self, source_id: str, label: str = "") -> dict[str, Any] | None:
        """Duplicate an existing MCP server cleanly so multiple accounts/keys can run side by side."""
        with self._connect() as conn:
            row = conn.execute("SELECT * FROM mcp_servers WHERE id = ?", (source_id,)).fetchone()
            if not row:
                return None
            src = dict(row)
            base_id = re.sub(r"__acc\d+$", "", str(src["id"]))
            idx = 2
            new_id = f"{base_id}__acc{idx}"
            while conn.execute("SELECT 1 FROM mcp_servers WHERE id = ?", (new_id,)).fetchone():
                idx += 1
                new_id = f"{base_id}__acc{idx}"
            tag = label.strip() or f"Account #{idx}"
            base_name = re.sub(r"\s*\[Account #\d+\]$", "", str(src.get("name") or base_id)).strip()
            new_name = f"{base_name} [{tag}]"
            conn.execute(
                """
                INSERT INTO mcp_servers (id, name, transport, command_or_url, env_json, enabled, tools_count)
                VALUES (?, ?, ?, ?, ?, 1, ?)
                """,
                (new_id, new_name, src["transport"], src["command_or_url"], src.get("env_json") or "{}", int(src.get("tools_count") or 0)),
            )
        return next((m for m in self.list_mcp_servers() if m["id"] == new_id), None)

    def disconnect_mcp_server(self, server_id: str, vault: Any | None = None) -> None:
        """Clear probed & auth token state for an MCP server so it cleanly shows Not Connected."""
        sid = str(server_id or "").strip()
        if not sid:
            return
        self.set_setting(f"mcp_probed:{sid}", "")
        if vault is not None:
            try:
                if hasattr(vault, "clear_platform_secret"):
                    vault.clear_platform_secret(f"mcp:{sid}")
                else:
                    vault.set_platform_secret(f"mcp:{sid}", {"token": ""})
            except Exception:
                pass
            try:
                vault.set_oauth_token(sid, {})
            except Exception:
                pass

    def add_schedule(self, prompt: str, cron_expr: str = "", run_at: float = 0.0, thread_id: str = "") -> str:
        sid = uuid.uuid4().hex[:12]
        with self._connect() as conn:
            conn.execute(
                "INSERT INTO schedules (id, prompt, cron_expr, run_at, thread_id, enabled) VALUES (?, ?, ?, ?, ?, 1)",
                (sid, prompt, cron_expr, run_at, thread_id),
            )
        return sid

    def list_schedules(self) -> list[dict[str, Any]]:
        with self._connect() as conn:
            return [dict(r) for r in conn.execute("SELECT * FROM schedules ORDER BY id DESC")]

    # --- Persistent Message Queue ---
    def enqueue_message(
        self,
        thread_id: str,
        prompt: str,
        attachments: list[dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        qid = uuid.uuid4().hex[:12]
        now = time.time()
        with self._connect() as conn:
            row = conn.execute("SELECT COALESCE(MAX(position), 0) AS mp FROM message_queue WHERE thread_id = ?", (thread_id,)).fetchone()
            pos = int(row["mp"] or 0) + 1
            conn.execute(
                "INSERT INTO message_queue (id, thread_id, prompt, attachments_json, position, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                (qid, thread_id, prompt.strip(), json.dumps(attachments or []), pos, now),
            )
        return {"id": qid, "thread_id": thread_id, "prompt": prompt.strip(), "attachments": attachments or [], "position": pos, "created_at": now}

    def list_queue(self, thread_id: str) -> list[dict[str, Any]]:
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT * FROM message_queue WHERE thread_id = ? ORDER BY position ASC, created_at ASC",
                (thread_id,),
            ).fetchall()
        out = []
        for r in rows:
            d = dict(r)
            d["attachments"] = json.loads(d.pop("attachments_json", "[]") or "[]")
            out.append(d)
        return out

    def pop_next_queued(self, thread_id: str) -> dict[str, Any] | None:
        with self._connect() as conn:
            row = conn.execute(
                "SELECT * FROM message_queue WHERE thread_id = ? ORDER BY position ASC, created_at ASC LIMIT 1",
                (thread_id,),
            ).fetchone()
            if not row:
                return None
            conn.execute("DELETE FROM message_queue WHERE id = ?", (row["id"],))
        d = dict(row)
        d["attachments"] = json.loads(d.pop("attachments_json", "[]") or "[]")
        return d

    def promote_queued(self, thread_id: str, queue_id: str) -> list[dict[str, Any]]:
        """Move a queued message to the very front of the queue."""
        with self._connect() as conn:
            row = conn.execute("SELECT COALESCE(MIN(position), 1) AS mp FROM message_queue WHERE thread_id = ?", (thread_id,)).fetchone()
            top_pos = int(row["mp"] or 1) - 1
            conn.execute(
                "UPDATE message_queue SET position = ? WHERE id = ? AND thread_id = ?",
                (top_pos, queue_id, thread_id),
            )
        return self.list_queue(thread_id)

    def remove_queued(self, queue_id: str) -> None:
        with self._connect() as conn:
            conn.execute("DELETE FROM message_queue WHERE id = ?", (queue_id,))

    def clear_queue(self, thread_id: str) -> None:
        with self._connect() as conn:
            conn.execute("DELETE FROM message_queue WHERE thread_id = ?", (thread_id,))

    # --- Saved Multi-Account Switcher (Account & CLI) ---
    def list_saved_accounts(self, provider: str = "") -> list[dict[str, Any]]:
        with self._connect() as conn:
            if provider:
                rows = conn.execute(
                    "SELECT * FROM saved_accounts WHERE provider = ? ORDER BY is_active DESC, last_used_at DESC",
                    (provider,),
                ).fetchall()
            else:
                rows = conn.execute(
                    "SELECT * FROM saved_accounts ORDER BY is_active DESC, last_used_at DESC"
                ).fetchall()
        return [dict(r) for r in rows]

    def upsert_saved_account(
        self,
        email: str,
        name: str = "",
        provider: str = "google",
        plan_label: str = "Standard",
        secret_ref: str = "",
        activate: bool = True,
        account_id: str = "",
    ) -> dict[str, Any]:
        aid = account_id or f"acct_{uuid.uuid4().hex[:10]}"
        now = time.time()
        with self._connect() as conn:
            existing = conn.execute(
                "SELECT id FROM saved_accounts WHERE provider = ? AND lower(email) = lower(?)",
                (provider, email.strip()),
            ).fetchone()
            if existing:
                aid = existing["id"]
            if activate:
                conn.execute("UPDATE saved_accounts SET is_active = 0 WHERE provider = ?", (provider,))
            conn.execute(
                """
                INSERT OR REPLACE INTO saved_accounts
                (id, provider, name, email, plan_label, secret_ref, is_active, last_used_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (aid, provider, name.strip() or email.strip(), email.strip(), plan_label, secret_ref, 1 if activate else 0, now),
            )
        return next(a for a in self.list_saved_accounts(provider) if a["id"] == aid)

    def switch_saved_account(self, account_id: str) -> dict[str, Any] | None:
        now = time.time()
        with self._connect() as conn:
            row = conn.execute("SELECT * FROM saved_accounts WHERE id = ?", (account_id,)).fetchone()
            if not row:
                return None
            prov = row["provider"]
            conn.execute("UPDATE saved_accounts SET is_active = 0 WHERE provider = ?", (prov,))
            conn.execute("UPDATE saved_accounts SET is_active = 1, last_used_at = ? WHERE id = ?", (now, account_id))
            updated = conn.execute("SELECT * FROM saved_accounts WHERE id = ?", (account_id,)).fetchone()
        return dict(updated) if updated else None

    def sign_out_saved_account(self, provider: str = "google") -> None:
        with self._connect() as conn:
            conn.execute("UPDATE saved_accounts SET is_active = 0 WHERE provider = ?", (provider,))

    def delete_saved_account(self, account_id: str) -> None:
        with self._connect() as conn:
            conn.execute("DELETE FROM saved_accounts WHERE id = ?", (account_id,))

    # --- Skills, Plugins & Slash Commands ---
    def list_skills(self) -> list[dict[str, Any]]:
        with self._connect() as conn:
            return [dict(r) for r in conn.execute("SELECT * FROM skills ORDER BY updated_at DESC")]

    def save_skill(self, name: str, description: str, instructions: str, skill_id: str = "") -> dict[str, Any]:
        clean_name = name.strip()
        now = time.time()
        with self._connect() as conn:
            if not skill_id:
                existing = conn.execute(
                    "SELECT id FROM skills WHERE LOWER(name) = LOWER(?)",
                    (clean_name,),
                ).fetchone()
                sid = existing["id"] if existing else f"sk_{uuid.uuid4().hex[:10]}"
            else:
                sid = skill_id
            conn.execute(
                "INSERT OR REPLACE INTO skills (id, name, description, instructions, enabled, updated_at) VALUES (?, ?, ?, ?, 1, ?)",
                (sid, clean_name, description.strip(), instructions.strip(), now),
            )
            row = conn.execute("SELECT * FROM skills WHERE id = ?", (sid,)).fetchone()
        return dict(row)

    def delete_skill(self, skill_id: str) -> None:
        with self._connect() as conn:
            conn.execute("DELETE FROM skills WHERE id = ?", (skill_id,))

    def toggle_skill(self, skill_id: str, enabled: bool) -> None:
        with self._connect() as conn:
            conn.execute(
                "UPDATE skills SET enabled = ?, updated_at = ? WHERE id = ? OR LOWER(name) = LOWER(?)",
                (1 if enabled else 0, time.time(), skill_id, skill_id),
            )

    def list_slash_commands(self) -> list[dict[str, Any]]:
        with self._connect() as conn:
            return [dict(r) for r in conn.execute("SELECT * FROM slash_commands ORDER BY cmd ASC")]

    def save_slash_command(self, cmd: str, title: str, prompt_template: str) -> dict[str, Any]:
        clean = cmd.strip()
        if not clean.startswith("/"):
            clean = "/" + clean
        with self._connect() as conn:
            conn.execute(
                "INSERT OR REPLACE INTO slash_commands (cmd, title, prompt_template, enabled) VALUES (?, ?, ?, 1)",
                (clean, title.strip() or clean, prompt_template.strip()),
            )
            row = conn.execute("SELECT * FROM slash_commands WHERE cmd = ?", (clean,)).fetchone()
        return dict(row)

    def delete_slash_command(self, cmd: str) -> list[dict[str, Any]]:
        clean = cmd.strip()
        if clean and not clean.startswith("/"):
            clean = "/" + clean
        with self._connect() as conn:
            conn.execute("DELETE FROM slash_commands WHERE cmd = ? OR cmd = ?", (cmd.strip(), clean))
        return self.list_slash_commands()

    # --- 100-Day Social Campaign Queue (Instagram + YouTube) ---
    def enqueue_social_batch(self, items: list[dict[str, Any]]) -> list[dict[str, Any]]:
        if not items:
            return []
        now = time.time()
        inserted: list[dict[str, Any]] = []
        with self._connect() as conn:
            for idx, it in enumerate(items):
                pid = str(it.get("id") or "").strip() or f"sp_{uuid.uuid4().hex[:10]}"
                vpath = str(it.get("video_path") or "")
                status = str(it.get("status") or ("RENDERED" if vpath else "PENDING"))
                conn.execute(
                    """
                    INSERT OR REPLACE INTO social_queue
                    (id, batch_id, scheduled_date, schedule_time, platforms, title, caption, topic, source_ref,
                     aspect, duration_sec, video_path, video_uri, thumb_uri, status, ig_status, yt_status, fb_status, last_error, retry_count, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        pid,
                        str(it.get("batch_id") or ""),
                        str(it.get("scheduled_date") or ""),
                        str(it.get("schedule_time") or "19:00"),
                        str(it.get("platforms") or "instagram,youtube"),
                        str(it.get("title") or "JarvisOS Short"),
                        str(it.get("caption") or ""),
                        str(it.get("topic") or ""),
                        str(it.get("source_ref") or ""),
                        int(it.get("aspect") or 0),
                        int(it.get("duration_sec") or 16),
                        vpath,
                        str(it.get("video_uri") or ""),
                        str(it.get("thumb_uri") or ""),
                        status,
                        str(it.get("ig_status") or ""),
                        str(it.get("yt_status") or ""),
                        str(it.get("fb_status") or ""),
                        str(it.get("last_error") or ""),
                        int(it.get("retry_count") or 0),
                        now + idx * 0.001,
                        now,
                    ),
                )
                row = dict(it)
                row["id"] = pid
                row["status"] = status
                inserted.append(row)
        return inserted

    def upsert_single_video_to_studio(self, res: dict[str, Any]) -> dict[str, Any] | None:
        vp = str((res or {}).get("video_path") or "").strip()
        if not vp:
            return None
        sid = str(res.get("studio_id") or "").strip()
        with self._connect() as conn:
            if not sid:
                r = conn.execute("SELECT id FROM social_queue WHERE video_path = ? LIMIT 1", (vp,)).fetchone()
                if r:
                    sid = str(r["id"])
        if not sid:
            sid = f"sp_{uuid.uuid4().hex[:12]}"
        sched_date = str(res.get("scheduled_date") or "").strip()
        status = "RENDERED" if sched_date else "DRAFT"
        title = str(res.get("title") or "JarvisOS Short").strip()[:110]
        item = {
            "id": sid,
            "batch_id": str(res.get("batch_id") or "single"),
            "scheduled_date": sched_date,
            "schedule_time": str(res.get("schedule_time") or self.get_setting("social_schedule_time", "19:00")),
            "platforms": str(res.get("platforms") or self.get_setting("social_default_platforms", "instagram,youtube")),
            "title": title,
            "caption": str(res.get("caption") or f"{title}\n#JarvisOS #Shorts #Reels"),
            "topic": str(res.get("topic") or title),
            "source_ref": str(res.get("source_ref") or ""),
            "aspect": int(res.get("aspect") or 0),
            "duration_sec": int(res.get("duration_sec") or 16),
            "video_path": vp,
            "video_uri": str(res.get("video_uri") or ""),
            "thumb_uri": str(res.get("thumb_uri") or ""),
            "status": status,
        }
        inserted = self.enqueue_social_batch([item])
        return inserted[0] if inserted else item

    def list_social_queue(self, filter_status: str = "all", limit: int = 250) -> list[dict[str, Any]]:
        lim = max(1, min(500, int(limit or 250)))
        fs = (filter_status or "all").strip().lower()
        order_sql = (
            "ORDER BY CASE status WHEN 'WAITING_NET' THEN 0 WHEN 'UPLOADING' THEN 1 "
            "WHEN 'PENDING' THEN 2 WHEN 'RENDERED' THEN 3 WHEN 'DRAFT' THEN 4 "
            "WHEN 'PAUSED' THEN 5 WHEN 'FAILED' THEN 6 ELSE 7 END, "
            "CASE WHEN TRIM(COALESCE(scheduled_date,''))='' THEN 1 ELSE 0 END ASC, "
            "scheduled_date ASC, schedule_time ASC, created_at DESC LIMIT ?"
        )
        with self._connect() as conn:
            if fs == "scheduled":
                rows = conn.execute(
                    f"SELECT * FROM social_queue WHERE status IN ('PENDING','RENDERED') AND TRIM(COALESCE(scheduled_date,'')) != '' {order_sql}",
                    (lim,),
                ).fetchall()
            elif fs in ("waiting_net", "waiting"):
                rows = conn.execute(
                    f"SELECT * FROM social_queue WHERE status = 'WAITING_NET' {order_sql}",
                    (lim,),
                ).fetchall()
            elif fs and fs != "all":
                rows = conn.execute(
                    f"SELECT * FROM social_queue WHERE status = ? {order_sql}",
                    (fs.upper(), lim),
                ).fetchall()
            else:
                rows = conn.execute(
                    f"SELECT * FROM social_queue {order_sql}",
                    (lim,),
                ).fetchall()
        return [dict(r) for r in rows]

    def get_social_post(self, post_id: str) -> dict[str, Any] | None:
        with self._connect() as conn:
            row = conn.execute("SELECT * FROM social_queue WHERE id = ?", (post_id,)).fetchone()
        return dict(row) if row else None

    def update_social_post(self, post_id: str, fields: dict[str, Any]) -> None:
        if not post_id or not fields:
            return
        allowed = {
            "status", "video_path", "video_uri", "thumb_uri", "ig_status",
            "yt_status", "fb_status", "last_error", "retry_count",
            "title", "caption", "topic", "platforms", "scheduled_date", "schedule_time",
        }
        upd = {k: v for k, v in fields.items() if k in allowed}
        if not upd:
            return
        upd["updated_at"] = time.time()
        cols = ", ".join(f"{k} = ?" for k in upd)
        vals = list(upd.values()) + [post_id]
        with self._connect() as conn:
            conn.execute(f"UPDATE social_queue SET {cols} WHERE id = ?", vals)

    def edit_social_post(self, post_id: str, fields: dict[str, Any]) -> dict[str, Any]:
        pid = str(post_id or "").strip()
        if not pid:
            return {"ok": False, "error": "Missing post_id"}
        cur = self.get_social_post(pid)
        if not cur:
            return {"ok": False, "error": f"Post not found: {pid}"}
        upd: dict[str, Any] = {}
        if "title" in fields:
            upd["title"] = str(fields["title"] or "").strip()
        if "caption" in fields or "description" in fields:
            upd["caption"] = str(fields.get("caption", fields.get("description", "")) or "").strip()
        if "topic" in fields:
            upd["topic"] = str(fields["topic"] or "").strip()
        new_date = str(fields.get("scheduled_date", cur.get("scheduled_date") or "") or "").strip()
        if "scheduled_date" in fields:
            upd["scheduled_date"] = new_date
        if "schedule_time" in fields and str(fields["schedule_time"] or "").strip():
            upd["schedule_time"] = str(fields["schedule_time"]).strip()
        if "platforms" in fields and str(fields["platforms"] or "").strip():
            upd["platforms"] = str(fields["platforms"]).strip()
        if "status" in fields and str(fields["status"] or "").strip():
            st = str(fields["status"]).strip().upper()
            if st == "SCHEDULED":
                if not new_date:
                    import datetime as _dt
                    new_date = _dt.date.today().isoformat()
                    upd["scheduled_date"] = new_date
                st = "RENDERED" if str(cur.get("video_path") or "").strip() else "PENDING"
            upd["status"] = st
            if st in ("PENDING", "RENDERED", "WAITING_NET"):
                upd["last_error"] = ""
        elif "scheduled_date" in fields:
            if new_date and str(cur.get("status") or "").upper() in ("DRAFT", "PAUSED"):
                upd["status"] = "RENDERED" if str(cur.get("video_path") or "").strip() else "PENDING"
                upd["last_error"] = ""
            elif not new_date:
                upd["status"] = "DRAFT"
        if upd:
            self.update_social_post(pid, upd)
        return {"ok": True, "post": self.get_social_post(pid)}

    def bulk_spread_social_posts(self, start_date: str = "", daily_time: str = "", platforms: str = "") -> int:
        import datetime as _dt
        dtime = (daily_time or "").strip() or self.get_setting("social_schedule_time", "19:00")
        plats = (platforms or "").strip() or self.get_setting("social_default_platforms", "instagram,youtube")
        try:
            cur_dt = _dt.date.fromisoformat(start_date.strip()) if start_date.strip() else _dt.date.today()
        except Exception:
            cur_dt = _dt.date.today()
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT id, video_path FROM social_queue WHERE status IN ('DRAFT','PENDING','RENDERED','PAUSED','WAITING_NET') ORDER BY created_at ASC"
            ).fetchall()
            if not rows:
                return 0
            now = time.time()
            for idx, r in enumerate(rows):
                dt_s = (cur_dt + _dt.timedelta(days=idx)).isoformat()
                st = "RENDERED" if str(r["video_path"] or "").strip() else "PENDING"
                conn.execute(
                    "UPDATE social_queue SET scheduled_date = ?, schedule_time = ?, platforms = ?, status = ?, last_error = '', updated_at = ? WHERE id = ?",
                    (dt_s, dtime, plats, st, now, r["id"]),
                )
        return len(rows)

    def bulk_update_social_posts(self, filter_status: str = "scheduled", fields: dict[str, Any] | None = None) -> int:
        f = fields or {}
        rows = self.list_social_queue(filter_status or "scheduled", 500)
        append_tag = str(f.get("append_hashtags") or f.get("append_caption") or "").strip()
        cnt = 0
        for r in rows:
            if str(r.get("status") or "").upper() == "UPLOADED":
                continue
            fcopy = dict(f)
            if append_tag and append_tag not in str(r.get("caption") or ""):
                fcopy["caption"] = (str(r.get("caption") or "").strip() + "\n" + append_tag).strip()
            if self.edit_social_post(str(r["id"]), fcopy).get("ok"):
                cnt += 1
        return cnt

    def claim_social_post(self, post_id: str, allow_retry_failed: bool = False) -> dict[str, Any] | None:
        """Atomically claim a queued social post to prevent duplicate uploads."""
        if not post_id:
            return None
        now = time.time()
        stale_cutoff = now - 900.0
        allowed = ("PENDING", "RENDERED", "WAITING_NET", "FAILED", "DRAFT", "PAUSED") if allow_retry_failed else ("PENDING", "RENDERED", "WAITING_NET")
        placeholders = ",".join("?" for _ in allowed)
        with self._connect() as conn:
            conn.execute(
                """
                UPDATE social_queue
                SET status = CASE WHEN TRIM(COALESCE(video_path, '')) != '' THEN 'RENDERED' ELSE 'PENDING' END,
                    updated_at = ?
                WHERE status = 'UPLOADING' AND updated_at < ?
                """,
                (now, stale_cutoff),
            )
            cur = conn.execute(
                f"UPDATE social_queue SET status = 'UPLOADING', updated_at = ? WHERE id = ? AND status IN ({placeholders})",
                [now, post_id, *allowed],
            )
            if cur.rowcount != 1:
                return None
            row = conn.execute("SELECT * FROM social_queue WHERE id = ?", (post_id,)).fetchone()
        return dict(row) if row else None

    def delete_social_post(self, post_id: str) -> None:
        with self._connect() as conn:
            conn.execute("DELETE FROM social_queue WHERE id = ?", (post_id,))

    def clear_social_queue(self, filter_status: str = "all") -> None:
        with self._connect() as conn:
            if filter_status and filter_status.lower() != "all":
                conn.execute("DELETE FROM social_queue WHERE status = ?", (filter_status.upper(),))
            else:
                conn.execute("DELETE FROM social_queue")

    def get_due_social_posts(self, today_date: str, now_hm: str) -> list[dict[str, Any]]:
        with self._connect() as conn:
            rows = conn.execute(
                """
                SELECT * FROM social_queue
                WHERE status IN ('PENDING', 'RENDERED', 'WAITING_NET')
                  AND TRIM(COALESCE(scheduled_date, '')) != ''
                  AND (scheduled_date < ? OR (scheduled_date = ? AND schedule_time <= ?))
                ORDER BY CASE status WHEN 'WAITING_NET' THEN 0 ELSE 1 END, scheduled_date ASC, schedule_time ASC, created_at ASC LIMIT 6
                """,
                (today_date, today_date, now_hm),
            ).fetchall()
        return [dict(r) for r in rows]

    def get_social_stats(self) -> dict[str, Any]:
        counts = {"PENDING": 0, "RENDERED": 0, "UPLOADING": 0, "UPLOADED": 0, "FAILED": 0, "WAITING_NET": 0, "DRAFT": 0, "PAUSED": 0}
        next_run = ""
        next_title = ""
        with self._connect() as conn:
            for r in conn.execute("SELECT status, COUNT(*) AS cnt FROM social_queue GROUP BY status"):
                st = str(r["status"] or "").upper()
                counts[st] = int(r["cnt"])
            nxt = conn.execute(
                "SELECT scheduled_date, schedule_time, title FROM social_queue WHERE status IN ('PENDING','RENDERED','WAITING_NET') AND TRIM(COALESCE(scheduled_date,'')) != '' ORDER BY scheduled_date ASC, schedule_time ASC LIMIT 1"
            ).fetchone()
            if nxt:
                next_run = f"{nxt['scheduled_date']} {nxt['schedule_time']}"
                next_title = str(nxt["title"] or "")
        return {
            "total": sum(counts.values()),
            "pending": counts["PENDING"],
            "rendered": counts["RENDERED"],
            "uploading": counts["UPLOADING"],
            "uploaded": counts["UPLOADED"],
            "waiting_net": counts["WAITING_NET"],
            "draft": counts["DRAFT"],
            "paused": counts["PAUSED"],
            "scheduled": counts["PENDING"] + counts["RENDERED"],
            "failed": counts["FAILED"],
            "next_run": next_run,
            "next_title": next_title,
        }
