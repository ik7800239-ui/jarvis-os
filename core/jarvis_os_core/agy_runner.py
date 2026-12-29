"""Real Google Antigravity (`agy`) CLI Runner, Live Quota/Models Inspector & Multi-Account Manager.

Spawns `agy` on-demand (zero idle RAM overhead when inactive), parses `agy models` and
`agy usage` (5-hour & 7-day quota limits + IST reset times), manages external-browser OAuth
via `agy login --no-browser`, snapshots/switches multiple Google accounts safely, and streams
`--output-format stream-json` events incrementally over HTTP polling or synchronous calls.
"""

from __future__ import annotations

import json
import os
import re
import select
import shlex
import shutil
import struct
import subprocess
import tempfile
import threading
import time
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any, Callable


def _is_antigem_home(home_path: Path | None = None) -> bool:
    forced = str(os.environ.get("JARVIS_BRIDGE_ENV") or "").strip().lower()
    if forced:
        return forced == "antigem"
    s = str(home_path or Path.home()).replace("\\", "/")
    return s.startswith(("/data/user/0/ai.antigem/files/home", "/data/data/ai.antigem/files/home"))


def sync_agy_mcp_config(
    home: Path | None = None,
    mcp_entries: list[dict[str, Any]] | None = None,
    bridge_url: str = "",
) -> list[str]:
    """Populate ~/.gemini/config/mcp_config.json & ~/.gemini/antigravity/mcp_config.json safely without colliding with AntiGem."""
    root_home = home or Path.home()
    if _is_antigem_home(root_home):
        return []
    resolved_bridge = (bridge_url or "").strip()
    if not resolved_bridge:
        url_file = root_home / ".jarvis-bridge" / "url"
        if url_file.is_file():
            try:
                resolved_bridge = url_file.read_text(encoding="utf-8", errors="ignore").strip()
            except Exception:
                pass
    if not resolved_bridge:
        resolved_bridge = "http://127.0.0.1:18775"
    mcp_endpoint = resolved_bridge.rstrip("/")
    if not mcp_endpoint.endswith("/mcp"):
        mcp_endpoint += "/mcp"

    targets = [
        root_home / ".gemini" / "config" / "mcp_config.json",
        root_home / ".gemini" / "antigravity" / "mcp_config.json",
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
            # Prune unauthenticated broken OAuth video/SaaS entries previously injected (prevents 429 & 20s agy hangs)
            for _stale_id in ("heygen", "invideo", "ghostviral", "varg", "varg_skills", "pictory", "stitch"):
                _existing = servers.get(_stale_id)
                if isinstance(_existing, dict):
                    _hdrs = _existing.get("headers") if isinstance(_existing.get("headers"), dict) else {}
                    _has_auth = any(str(v).strip() for v in _hdrs.values())
                    if not _has_auth:
                        servers.pop(_stale_id, None)
            servers["jarvis_os"] = {"serverUrl": mcp_endpoint, "disabled": False}
            for ent in mcp_entries or []:
                if not isinstance(ent, dict):
                    continue
                sid = str(ent.get("id") or "").strip()
                tr = str(ent.get("transport") or "http").strip().lower()
                cu = str(ent.get("command_or_url") or "").strip()
                tok = str(ent.get("token") or "").strip()
                auth_t = str(ent.get("auth_type") or "").strip().lower()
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
                        dl_dir = "/sdcard/Download" if os.path.isdir("/sdcard/Download") else str(root_home / "Downloads")
                        if "mcp-hfspace" in cu or "hfspace" in sid:
                            argv = [f"--work-dir={dl_dir}" if a.startswith("--work-dir=") else a for a in argv]
                            if not any(a.startswith("--work-dir") for a in argv):
                                argv.append(f"--work-dir={dl_dir}")
                        rec_s: dict[str, Any] = {"command": argv[0], "args": argv[1:], "disabled": False}
                        env_s: dict[str, str] = {}
                        if "mcp-hfspace" in cu or "hfspace" in sid:
                            env_s["MCP_HF_WORK_DIR"] = dl_dir
                        if tok:
                            env_s.update({"MCP_TOKEN": tok, "API_KEY": tok, "ACCESS_TOKEN": tok})
                            if "hf" in sid or "hfspace" in cu or "huggingface" in cu:
                                env_s["HF_TOKEN"] = tok
                        if env_s:
                            rec_s["env"] = env_s
                        servers[sid] = rec_s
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

    # Ensure config.json permits mcp(*) when empty or missing
    cfg_main = root_home / ".gemini" / "config" / "config.json"
    try:
        cfg_main.parent.mkdir(parents=True, exist_ok=True)
        cur_cfg: dict[str, Any] = {}
        if cfg_main.is_file() and cfg_main.stat().st_size > 0:
            try:
                loaded_c = json.loads(cfg_main.read_text(encoding="utf-8", errors="ignore"))
                if isinstance(loaded_c, dict):
                    cur_cfg = loaded_c
            except Exception:
                cur_cfg = {}
        us = cur_cfg.get("userSettings") if isinstance(cur_cfg.get("userSettings"), dict) else {}
        gpg = us.get("globalPermissionGrants") if isinstance(us.get("globalPermissionGrants"), dict) else {}
        allow = list(gpg.get("allow") or [])
        if "mcp(*)" not in allow:
            allow.append("mcp(*)")
            gpg["allow"] = allow
            us["globalPermissionGrants"] = gpg
            cur_cfg["userSettings"] = us
            cfg_main.write_text(json.dumps(cur_cfg, indent=2, ensure_ascii=False), encoding="utf-8")
    except Exception:
        pass
    return written


ANSI_RE = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]|\r")
QUOTA_LINE_RE = re.compile(
    r"^(?P<group>.+?)(?:\t+|\s{2,})(?P<window>(?:Weekly|Five Hour|5h|7d|Daily).*?Limit\s*Remaining)(?:\t+|\s{2,})(?P<pct>\d+(?:\.\d+)?)%(?:\t+|\s{2,})(?P<reset>.+)$",
    re.IGNORECASE,
)
DEFAULT_AGY_MODELS: list[dict[str, str]] = [
    {"id": "gemini-4-hydrogen-xhigh", "name": "Gemini Hydrogen (XHigh)", "effort": "xhigh", "family": "hydrogen"},
    {"id": "gemini-4-hydrogen-high", "name": "Gemini Hydrogen (High)", "effort": "high", "family": "hydrogen"},
    {"id": "gemini-4-hydrogen-medium", "name": "Gemini Hydrogen (Medium)", "effort": "medium", "family": "hydrogen"},
    {"id": "gemini-4-hydrogen-low", "name": "Gemini Hydrogen (Low)", "effort": "low", "family": "hydrogen"},
    {"id": "gemini-helium-xhigh", "name": "Gemini Helium (XHigh)", "effort": "xhigh", "family": "helium"},
    {"id": "gemini-helium-high", "name": "Gemini Helium (High)", "effort": "high", "family": "helium"},
    {"id": "gemini-helium-medium", "name": "Gemini Helium (Medium)", "effort": "medium", "family": "helium"},
    {"id": "gemini-helium-low", "name": "Gemini Helium (Low)", "effort": "low", "family": "helium"},
]
THINK_TAG_RE = re.compile(r"<think(?:ing|ought)?>[\s\S]*?(?:</think(?:ing|ought)?>|$)", re.IGNORECASE)


def find_agy_binary() -> str:
    found = shutil.which("agy")
    if found:
        return found
    for cand in (
        Path.home() / ".local" / "bin" / "agy",
        Path("/data/data/com.termux/files/home/.local/bin/agy"),
    ):
        if cand.is_file() and os.access(cand, os.X_OK):
            return str(cand)
    return ""


def strip_thinking(text: str) -> str:
    cleaned = THINK_TAG_RE.sub("", text or "")
    cleaned = re.sub(r"^(?:ERROR:\s*logging before google\.Init|.*server_zerog\.go.*)$", "", cleaned, flags=re.MULTILINE)
    return re.sub(r"\n{3,}", "\n\n", cleaned).strip()


def parse_agy_models(raw: str) -> list[dict[str, str]]:
    out: list[dict[str, str]] = []
    seen: set[str] = set()
    for line in (raw or "").splitlines():
        clean = ANSI_RE.sub("", line).strip()
        if not clean or clean.startswith(("ERROR:", "Fetching")) or "server_zerog.go" in clean:
            continue
        m = re.match(r"^(gemini-[a-z0-9._-]+)\s+(.+)$", clean, re.IGNORECASE)
        if not m:
            continue
        mid = m.group(1).strip()
        if mid in seen:
            continue
        seen.add(mid)
        name = m.group(2).strip()
        effort = "high"
        for lvl in ("xhigh", "high", "medium", "low"):
            if mid.lower().endswith("-" + lvl):
                effort = lvl
                break
        family = "helium" if "helium" in mid.lower() else ("hydrogen" if "hydrogen" in mid.lower() else "gemini")
        out.append({"id": mid, "name": name, "effort": effort, "family": family})
    return out


def parse_agy_usage(raw: str) -> dict[str, Any]:
    lines: list[str] = []
    quotas: list[dict[str, Any]] = []
    five_left: float | None = None
    seven_left: float | None = None
    five_reset = ""
    seven_reset = ""
    for line in (raw or "").splitlines():
        clean = ANSI_RE.sub("", line).strip()
        if not clean or clean.startswith(("ERROR:", "Fetching")) or "server_zerog.go" in clean:
            continue
        lines.append(clean)
        m = QUOTA_LINE_RE.match(clean)
        if m:
            grp = m.group("group").strip()
            win = m.group("window").strip()
            pct = float(m.group("pct"))
            rst = m.group("reset").strip()
            kind = "five_hour" if ("five" in win.lower() or "5h" in win.lower()) else ("seven_day" if ("week" in win.lower() or "7d" in win.lower()) else "other")
            quotas.append({
                "group": grp,
                "window": win,
                "kind": kind,
                "percent_left": pct,
                "resets_at": rst,
            })
            if kind == "five_hour" and (five_left is None or grp.lower().startswith("gemini")):
                five_left = pct
                five_reset = rst
            elif kind == "seven_day" and (seven_left is None or grp.lower().startswith("gemini")):
                seven_left = pct
                seven_reset = rst
    return {
        "quotas": quotas,
        "five_hour_left": five_left,
        "five_hour_reset": five_reset,
        "seven_day_left": seven_left,
        "seven_day_reset": seven_reset,
        "usage_raw": "\n".join(lines).strip(),
    }


class AgyManager:
    def __init__(self, profiles_dir: Path | None = None) -> None:
        self.home = Path.home()
        self.profiles_dir = profiles_dir or (self.home / ".jarvis-agy-profiles")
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
        self._load_disk_cache()

    @staticmethod
    def _is_pid_alive(pid: int) -> bool:
        if pid <= 0:
            return False
        try:
            os.kill(pid, 0)
            return True
        except Exception:
            return False

    def _persist_job(self, job_id: str) -> None:
        job = self._jobs.get(job_id)
        if not job:
            return
        try:
            self.jobs_dir.mkdir(parents=True, exist_ok=True)
            cond = job.get("_cond")
            if cond is not None:
                with cond:
                    snap = {
                        "id": job_id,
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
                    "id": job_id,
                    "model": job.get("model", ""),
                    "pid": int(job.get("pid") or 0),
                    "done": bool(job.get("done")),
                    "stopped": bool(job.get("stopped")),
                    "events": list(job.get("events") or [])[-180:],
                    "result": job.get("result"),
                    "updated_at": time.time(),
                }
            jf = self.jobs_dir / f"{job_id}.json"
            tmp = self.jobs_dir / f"{job_id}.tmp"
            tmp.write_text(json.dumps(snap, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp, jf)
            all_jf = sorted(self.jobs_dir.glob("agy-*.json"), key=lambda p: p.stat().st_mtime, reverse=True)
            for old_f in all_jf[40:]:
                try:
                    old_f.unlink()
                except Exception:
                    pass
        except Exception:
            pass

    def _load_job_disk(self, job_id: str) -> dict[str, Any] | None:
        safe_id = re.sub(r"[^a-zA-Z0-9_-]", "", job_id or "")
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

    def _load_disk_cache(self) -> None:
        try:
            cf = self.profiles_dir / "status_cache.json"
            if cf.is_file():
                d = json.loads(cf.read_text(encoding="utf-8"))
                if isinstance(d, dict):
                    self._cache.update(d)
        except Exception:
            pass

    def _save_disk_cache(self) -> None:
        try:
            self.profiles_dir.mkdir(parents=True, exist_ok=True)
            (self.profiles_dir / "status_cache.json").write_text(json.dumps(self._cache, indent=2), encoding="utf-8")
        except Exception:
            pass

    def _run_cli(self, args: list[str], timeout_sec: int = 32) -> tuple[bool, str]:
        agy_bin = find_agy_binary()
        if not agy_bin:
            return False, "agy CLI not installed"
        try:
            p = subprocess.run([agy_bin, *args], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=timeout_sec)
            out = (p.stdout or "") + "\n" + (p.stderr or "")
            return p.returncode == 0, out.strip()
        except Exception as exc:
            return False, str(exc)

    def _candidate_token_files(self) -> list[Path]:
        cli_dir = self.token_file.parent / "antigravity-cli"
        return [
            cli_dir / "antigravity-oauth-token-unified",
            cli_dir / "antigravity-oauth-token",
            self.token_file,
        ]

    def read_token_json(self) -> dict[str, Any]:
        for tf in self._candidate_token_files():
            try:
                if tf.is_file() and tf.stat().st_size > 2:
                    data = json.loads(tf.read_text(encoding="utf-8", errors="ignore"))
                    if isinstance(data, dict) and data:
                        return data
            except Exception:
                continue
        return {}

    def is_signed_in(self) -> bool:
        for tf in self._candidate_token_files():
            try:
                if not tf.is_file() or tf.stat().st_size <= 2:
                    continue
                tok = json.loads(tf.read_text(encoding="utf-8", errors="ignore"))
                if not isinstance(tok, dict):
                    continue
                inner = tok.get("token") if isinstance(tok.get("token"), dict) else {}
                if inner.get("refresh_token") or inner.get("access_token") or tok.get("id_token_email") or tok.get("email"):
                    return True
            except Exception:
                continue
        cached_u = self._cache.get("usage") if isinstance(self._cache.get("usage"), dict) else {}
        return bool(self._cache.get("email") and (cached_u.get("quotas") or cached_u.get("five_hour_left") is not None))

    def active_email(self) -> str:
        for tf in self._candidate_token_files():
            try:
                if not tf.is_file() or tf.stat().st_size <= 2:
                    continue
                tok = json.loads(tf.read_text(encoding="utf-8", errors="ignore"))
                if isinstance(tok, dict):
                    em = str(tok.get("id_token_email") or tok.get("email") or tok.get("account_email") or "").strip()
                    if em:
                        return em
            except Exception:
                continue
        return str(self._cache.get("email") or "").strip()

    def active_tier(self) -> str:
        tok = self.read_token_json()
        tier = str(tok.get("tier_display_name") or tok.get("tier") or "").strip()
        if tier:
            return tier
        return "Google AI Pro" if self.active_email() else ""

    def _read_accounts_idx(self) -> dict[str, Any]:
        try:
            if self.accounts_file.is_file():
                d = json.loads(self.accounts_file.read_text(encoding="utf-8"))
                if isinstance(d, dict):
                    return {"active_id": d.get("active_id", ""), "accounts": list(d.get("accounts", []))}
        except Exception:
            pass
        return {"active_id": "", "accounts": []}

    def _write_accounts_idx(self, st: dict[str, Any]) -> None:
        self.profiles_dir.mkdir(parents=True, exist_ok=True)
        self.accounts_file.write_text(json.dumps(st, indent=2), encoding="utf-8")

    def list_accounts(self) -> list[dict[str, Any]]:
        cur_email = self.active_email().lower()
        st = self._read_accounts_idx()
        merged: dict[str, dict[str, Any]] = {}
        for a in st.get("accounts", []):
            em = str(a.get("email") or "").strip()
            if not em:
                continue
            key = em.lower()
            merged[key] = {
                "id": a.get("id") or key,
                "email": em,
                "name": a.get("name") or em.split("@")[0],
                "source": a.get("source") or "jarvis",
                "last_used_at": a.get("last_used_at", ""),
                "active": key == cur_email and bool(cur_email),
            }
        # Also discover saved Google accounts safely (read-only metadata)
        if self.antigem_accts_dir.is_dir():
            for fp in sorted(self.antigem_accts_dir.glob("*.json")):
                try:
                    raw = json.loads(fp.read_text(encoding="utf-8", errors="ignore"))
                    em = str(raw.get("email") or fp.stem).strip()
                    key = em.lower()
                    if em and key not in merged:
                        merged[key] = {
                            "id": key,
                            "email": em,
                            "name": str(raw.get("name") or em.split("@")[0]),
                            "source": "discovered",
                            "last_used_at": str(raw.get("usedAt") or ""),
                            "active": key == cur_email and bool(cur_email),
                        }
                except Exception:
                    continue
        if cur_email and cur_email not in merged:
            merged[cur_email] = {
                "id": cur_email,
                "email": self.active_email(),
                "name": self.active_email().split("@")[0],
                "source": "active_token",
                "last_used_at": "",
                "active": True,
            }
        return sorted(merged.values(), key=lambda x: (not x["active"], x["email"]))

    def snapshot_account(self, label: str = "") -> dict[str, Any]:
        tok = self.read_token_json()
        if not tok:
            return {"ok": False, "error": "No active Antigravity OAuth token found to snapshot."}
        email = (label or self.active_email() or f"account_{int(time.time())}").strip()
        aid = re.sub(r"[^a-z0-9@._-]+", "_", email.lower())
        snap_dir = self.profiles_dir / aid
        snap_dir.mkdir(parents=True, exist_ok=True)
        (snap_dir / "jetski_token.json").write_text(json.dumps(tok, indent=2), encoding="utf-8")
        try:
            os.chmod(snap_dir / "jetski_token.json", 0o600)
        except Exception:
            pass
        st = self._read_accounts_idx()
        now_iso = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        rec = next((x for x in st["accounts"] if str(x.get("id")).lower() == aid or str(x.get("email")).lower() == email.lower()), None)
        if rec:
            rec["email"] = email
            rec["last_used_at"] = now_iso
        else:
            st["accounts"].append({"id": aid, "email": email, "name": email.split("@")[0], "source": "jarvis", "last_used_at": now_iso})
        st["active_id"] = aid
        self._write_accounts_idx(st)
        return {"ok": True, "email": email, "accounts": self.list_accounts()}

    def switch_account(self, email_or_id: str) -> dict[str, Any]:
        q = (email_or_id or "").strip().lower()
        if not q:
            return {"ok": False, "error": "Account email required"}
        tok_payload: dict[str, Any] | None = None
        for pdir in (self.profiles_dir / re.sub(r"[^a-z0-9@._-]+", "_", q),):
            cand = pdir / "jetski_token.json"
            if cand.is_file():
                tok_payload = json.loads(cand.read_text(encoding="utf-8"))
                break
        if tok_payload is None and self.antigem_accts_dir.is_dir():
            for fp in self.antigem_accts_dir.glob("*.json"):
                try:
                    raw = json.loads(fp.read_text(encoding="utf-8"))
                    em = str(raw.get("email") or fp.stem).strip().lower()
                    if em == q and isinstance(raw.get("token"), dict):
                        cur = self.read_token_json()
                        tok_payload = dict(raw["token"])
                        if cur.get("writer_id") and not tok_payload.get("writer_id"):
                            tok_payload["writer_id"] = cur["writer_id"]
                        break
                except Exception:
                    continue
        if tok_payload is None:
            return {"ok": False, "error": f"Saved token not found for {email_or_id}"}
        # Snapshot current before switching
        if self.is_signed_in():
            self.snapshot_account()
        payload_json = json.dumps(tok_payload, indent=2)
        targets = [tf for tf in self._candidate_token_files() if tf == self.token_file or tf.is_file() or tf.parent.is_dir()]
        for tf in targets:
            try:
                tf.parent.mkdir(parents=True, exist_ok=True)
                tf.write_text(payload_json, encoding="utf-8")
                os.chmod(tf, 0o600)
            except Exception:
                pass
        self._cache["fetched_at"] = 0.0
        st = self.get_status(force_refresh=True)
        return {"ok": True, "email": st.get("email", ""), "status": st}

    def delete_account(self, email_or_id: str) -> dict[str, Any]:
        q = (email_or_id or "").strip().lower()
        st = self._read_accounts_idx()
        st["accounts"] = [a for a in st["accounts"] if str(a.get("id", "")).lower() != q and str(a.get("email", "")).lower() != q]
        self._write_accounts_idx(st)
        pdir = self.profiles_dir / re.sub(r"[^a-z0-9@._-]+", "_", q)
        if pdir.is_dir():
            shutil.rmtree(pdir, ignore_errors=True)
        return {"ok": True, "accounts": self.list_accounts()}

    def _refresh_status_worker(self, target_email: str) -> None:
        try:
            ver_res: list[str] = [""]
            mod_res: list[tuple[bool, str]] = [(False, "")]
            use_res: list[tuple[bool, str]] = [(False, "")]

            def _ver() -> None:
                ok_v, out_v = self._run_cli(["--version"], timeout_sec=6)
                if ok_v or out_v:
                    ver_res[0] = next((l for l in out_v.splitlines() if "server_zerog" not in l and "ERROR:" not in l and l.strip()), "").strip()

            def _mods() -> None:
                mod_res[0] = self._run_cli(["models"], timeout_sec=32)

            def _use() -> None:
                use_res[0] = self._run_cli(["usage"], timeout_sec=32)

            threads = [
                threading.Thread(target=_ver, daemon=True),
                threading.Thread(target=_mods, daemon=True),
                threading.Thread(target=_use, daemon=True),
            ]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=34)

            m_ok, m_out = mod_res[0]
            u_ok, u_out = use_res[0]
            with self.lock:
                prev_models = list(self._cache.get("models") or DEFAULT_AGY_MODELS)
                prev_usage = dict(self._cache.get("usage") or {})
                models = parse_agy_models(m_out) if (m_ok and parse_agy_models(m_out)) else prev_models
                parsed_usage = parse_agy_usage(u_out) if (u_ok or "%" in u_out) else {}
                usage = parsed_usage if parsed_usage.get("quotas") or parsed_usage.get("five_hour_left") is not None else prev_usage
                self._cache = {
                    "fetched_at": time.time(),
                    "email": target_email,
                    "version": ver_res[0] or self._cache.get("version", ""),
                    "models": models,
                    "usage": usage,
                }
            self._save_disk_cache()
        finally:
            with self.lock:
                self._refreshing = False

    def get_status(self, force_refresh: bool = False) -> dict[str, Any]:
        agy_bin = find_agy_binary()
        installed = bool(agy_bin)
        email = self.active_email()
        signed_in = self.is_signed_in()
        now = time.time()
        with self.lock:
            email_changed = bool(email and self._cache.get("email") and self._cache.get("email") != email)
            if email_changed:
                self._cache["fetched_at"] = 0.0
                self._cache["usage"] = {}
            stale = (now - float(self._cache.get("fetched_at") or 0.0) > 90.0) or not self._cache.get("usage", {}).get("quotas")
            should_refresh = installed and signed_in and (force_refresh or stale or email_changed) and not self._refreshing
            if should_refresh:
                self._refreshing = True
            refreshing = bool(self._refreshing)
            ver = str(self._cache.get("version") or ("1.6.1" if installed else ""))
            models = list(self._cache.get("models") or (DEFAULT_AGY_MODELS if (installed and signed_in) else []))
            usage = dict(self._cache.get("usage") or {})

        if should_refresh:
            threading.Thread(target=self._refresh_status_worker, args=(email,), daemon=True).start()

        return {
            "ok": True,
            "installed": installed,
            "agy_bin": agy_bin,
            "agy_version": ver,
            "version": ver,
            "connected": bool(installed and signed_in),
            "refreshing": refreshing,
            "email": email,
            "tier": self.active_tier() if signed_in else "",
            "models": models,
            "quotas": usage.get("quotas", []),
            "five_hour_left": usage.get("five_hour_left"),
            "five_hour_reset": usage.get("five_hour_reset", ""),
            "seven_day_left": usage.get("seven_day_left"),
            "seven_day_reset": usage.get("seven_day_reset", ""),
            "usage_raw": usage.get("usage_raw", ""),
            "accounts": self.list_accounts(),
        }

    def _cleanup_login_proc(self) -> None:
        if self._login_proc is not None:
            try:
                if self._login_proc.stdout is not None:
                    self._login_proc.stdout.close()
            except Exception:
                pass
            try:
                if self._login_proc.stdin is not None:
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
        agy_bin = find_agy_binary()
        if not agy_bin:
            return {"ok": False, "error": "agy CLI not installed in Termux (~/.local/bin/agy)"}
        if self.is_signed_in():
            self.snapshot_account()
            if not add_account:
                return {"ok": True, "already_connected": True, "email": self.active_email()}
        self._cleanup_login_proc()
        prev_tok = json.dumps(self.read_token_json(), sort_keys=True)
        try:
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
                [agy_bin, "login"],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                env=env,
                text=True,
                bufsize=1,
            )
            self._login_proc = proc
            with self.lock:
                self._login_state = {"pending": True, "done": False, "ok": False, "error": "", "email": ""}

            buf: list[str] = []
            login_url = ""
            url_ready = threading.Event()

            def _watch_login() -> None:
                sent_enter = False
                nonlocal login_url
                try:
                    assert proc.stdout is not None
                    for line in proc.stdout:
                        clean = ANSI_RE.sub("", line)
                        buf.append(clean)
                        if not sent_enter and proc.stdin and ("Google OAuth" in clean or "Select login method" in clean):
                            sent_enter = True
                            try:
                                proc.stdin.write("\n")
                                proc.stdin.flush()
                            except Exception:
                                pass
                        joined = re.sub(r"\r?\n[ ]*", "", "".join(buf))
                        m = re.search(r"https://accounts\.google\.com/o/oauth2/auth[^\s\"'<>]+", joined)
                        if m and not login_url:
                            login_url = m.group(0)
                            url_ready.set()
                    rc = proc.wait()
                    new_tok = json.dumps(self.read_token_json(), sort_keys=True)
                    ok_done = rc == 0 or (self.is_signed_in() and new_tok != prev_tok)
                    if ok_done:
                        self.snapshot_account()
                        with self.lock:
                            self._cache["fetched_at"] = 0.0
                    with self.lock:
                        self._login_state = {
                            "pending": False,
                            "done": True,
                            "ok": bool(ok_done),
                            "email": self.active_email() if ok_done else "",
                            "error": "" if ok_done else (ANSI_RE.sub("", "".join(buf[-5:])).strip() or "Sign-in cancelled"),
                        }
                except Exception as ex:
                    with self.lock:
                        self._login_state = {"pending": False, "done": True, "ok": False, "email": "", "error": str(ex)}
                finally:
                    url_ready.set()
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

            threading.Thread(target=_watch_login, daemon=True).start()
            url_ready.wait(timeout=14.0)
            if login_url:
                return {"ok": True, "already_connected": False, "mode": "loopback_auto", "login_url": login_url}
            raw_tail = ANSI_RE.sub("", "".join(buf))[-400:]
            self._cleanup_login_proc()
            return {"ok": False, "error": "Could not capture OAuth URL from `agy login`", "raw": raw_tail}
        except Exception as exc:
            self._cleanup_login_proc()
            return {"ok": False, "error": str(exc)}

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
                return {"ok": False, "error": f"Callback request failed: {exc}"}
        m = re.search(r"[?&]code=([^&\s\"'<>]+)", raw)
        code = urllib.parse.unquote(m.group(1)) if m else raw
        if not code or len(code) < 8:
            return {"ok": False, "error": "Chrome me Google account tap karke back aayein (ya localhost redirect URL paste karein)."}
        if self._login_proc is not None and self._login_proc.stdin is not None:
            try:
                self._login_proc.stdin.write(code + "\n")
                self._login_proc.stdin.flush()
                for _ in range(14):
                    time.sleep(0.4)
                    st = self.get_login_status()
                    if st.get("done") and st.get("ok"):
                        return {"ok": True, "connected": True, "email": st.get("email", ""), "status": self.get_status(force_refresh=True)}
            except Exception:
                pass
        return {"ok": False, "error": "Chrome me 'Continue to Google Antigravity' tap karte hi login automatic complete ho jata hai."}

    def _run_job_worker(self, job_id: str, cmd: list[str], cwd: str) -> None:
        job = self._jobs[job_id]
        def push_ev(ev: dict[str, Any]) -> None:
            cond = job.get("_cond")
            if cond is not None:
                with cond:
                    job["events"].append(ev)
                    ev_cnt = len(job["events"])
                    cond.notify_all()
            else:
                with self.lock:
                    job["events"].append(ev)
                    ev_cnt = len(job["events"])
            if ev.get("type") in ("thinking", "tool_done", "notice") or ev_cnt % 6 == 0:
                self._persist_job(job_id)

        def is_stale_conv_err(txt: str) -> bool:
            low = (txt or "").lower()
            return "conversation" in low and any(w in low for w in ("not found", "does not exist", "unknown", "invalid", "expired"))

        def strip_conv_flag(raw_cmd: list[str]) -> tuple[list[str], bool]:
            out_cmd: list[str] = []
            removed = False
            i = 0
            while i < len(raw_cmd):
                if raw_cmd[i] == "--conversation" and i + 1 < len(raw_cmd):
                    removed = True
                    i += 2
                    continue
                out_cmd.append(raw_cmd[i])
                i += 1
            return out_cmd, removed

        def exec_once(run_cmd: list[str]) -> dict[str, Any]:
            proc = subprocess.Popen(
                run_cmd,
                cwd=cwd if os.path.isdir(cwd) else str(self.home),
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                bufsize=1,
            )
            job["proc"] = proc
            job["pid"] = proc.pid
            self._persist_job(job_id)
            agg_text: list[str] = []
            agg_thought: list[str] = []
            steps_out: list[dict[str, Any]] = []
            edited_files: list[str] = []
            conv_id = ""
            final_res: dict[str, Any] = {}

            def record_step(tn: str, ta: dict[str, Any], prev: str) -> None:
                srec = {"tool": tn, "args": ta, "output": prev[:2400], "preview": prev[:420]}
                steps_out.append(srec)
                if tn in ("write_file", "edit_file", "multi_edit", "write_to_file", "replace_file_content", "multi_replace_file_content"):
                    fp = str(ta.get("path") or ta.get("TargetFile") or ta.get("target_file") or ta.get("absolute_file_path") or "").strip()
                    if fp and fp not in edited_files:
                        edited_files.append(fp)
                push_ev({"type": "tool_done", "step": len(steps_out), **srec})

            assert proc.stdout is not None
            for line in proc.stdout:
                if job.get("stopped"):
                    break
                s = line.strip()
                if not s or "server_zerog.go" in s or s.startswith("ERROR: logging before google.Init"):
                    continue
                try:
                    obj = json.loads(s)
                except Exception:
                    continue
                ev = obj.get("event") or obj.get("type") or ""
                if ev == "init":
                    conv_id = str(obj.get("conversation_id") or (obj.get("init") or {}).get("conversation_id") or "")
                    actual_mod = str((obj.get("init") or {}).get("model") or job.get("model") or "")
                    job["conversation_id"] = conv_id
                    push_ev({"type": "thinking", "step": 1, "model": actual_mod, "conversation_id": conv_id})
                elif ev == "step_update" and isinstance(obj.get("step_update"), dict):
                    su = obj["step_update"]
                    st_type = str(su.get("step_type") or "").lower()
                    delta = str(su.get("text_delta") or su.get("delta") or "")
                    state = str(su.get("state") or su.get("status") or "").upper()
                    if "think" in st_type or "thought" in st_type or su.get("thinking") or su.get("thought"):
                        td = delta or str(su.get("thinking") or su.get("thought") or "")
                        if td:
                            agg_thought.append(td)
                            push_ev({"type": "thought", "step": len(steps_out) + 1, "text": td[:320]})
                    elif st_type in ("agent_response", "planner_response", "assistant", "text", "response") or (delta and not st_type and not su.get("tool_name")):
                        if delta:
                            agg_text.append(delta)
                            push_ev({"type": "delta", "text": delta})
                        pr = su.get("planner_response") if isinstance(su.get("planner_response"), dict) else {}
                        if pr:
                            pr_th = str(pr.get("thought") or pr.get("thinking") or "")
                            if pr_th:
                                agg_thought.append(pr_th)
                                push_ev({"type": "thought", "step": len(steps_out) + 1, "text": pr_th[:320]})
                            pr_txt = str(pr.get("modified_response") or pr.get("response") or "")
                            if pr_txt and not delta:
                                agg_text.append(pr_txt)
                                push_ev({"type": "delta", "text": pr_txt})
                            for tc_item in (pr.get("tool_calls") or []):
                                if isinstance(tc_item, dict):
                                    tname_p = str(tc_item.get("name") or "tool")
                                    raw_a = tc_item.get("arguments_json") or tc_item.get("arguments") or {}
                                    if isinstance(raw_a, str):
                                        try:
                                            raw_a = json.loads(raw_a)
                                        except Exception:
                                            raw_a = {"raw": raw_a}
                                    push_ev({"type": "tool_start", "step": len(steps_out) + 1, "tool": tname_p, "args": raw_a if isinstance(raw_a, dict) else {}})
                    elif isinstance(su.get("view_file"), dict):
                        vf = su["view_file"]
                        fp = str(vf.get("absolute_path_uri") or vf.get("AbsolutePath") or vf.get("path") or "").replace("file://", "")
                        if state in ("DONE", "COMPLETED", ""):
                            record_step("read_file", {"path": fp}, f"Read {os.path.basename(fp) or fp}")
                    elif isinstance(su.get("write_to_file"), dict):
                        wf = su["write_to_file"]
                        fp = str(wf.get("TargetFile") or wf.get("target_file") or wf.get("path") or "").replace("file://", "")
                        if state in ("DONE", "COMPLETED", ""):
                            record_step("write_file", {"path": fp}, f"Wrote {os.path.basename(fp) or fp}")
                    elif isinstance(su.get("replace_file_content"), dict) or isinstance(su.get("multi_replace_file_content"), dict):
                        rf = su.get("replace_file_content") or su.get("multi_replace_file_content") or {}
                        fp = str(rf.get("TargetFile") or rf.get("target_file") or rf.get("path") or "").replace("file://", "")
                        if state in ("DONE", "COMPLETED", ""):
                            record_step("edit_file", {"path": fp}, f"Edited {os.path.basename(fp) or fp}")
                    elif isinstance(su.get("list_dir"), dict):
                        ld = su["list_dir"]
                        dp = str(ld.get("DirectoryPath") or ld.get("directory_path") or ld.get("path") or ".").replace("file://", "")
                        if state in ("DONE", "COMPLETED", ""):
                            record_step("list_files", {"path": dp}, f"Listed {dp}")
                    elif isinstance(su.get("run_command"), dict):
                        rc_obj = su["run_command"]
                        cmd_s = str(rc_obj.get("CommandLine") or rc_obj.get("command") or "")
                        out_s = str(su.get("output") or su.get("result") or delta or rc_obj.get("output") or "executed")
                        if state in ("DONE", "COMPLETED"):
                            record_step("run_command", {"command": cmd_s}, out_s)
                        else:
                            push_ev({"type": "tool_start", "step": len(steps_out) + 1, "tool": "run_command", "args": {"command": cmd_s}})
                    elif isinstance(su.get("grep_search"), dict) or isinstance(su.get("find_by_name"), dict):
                        so = su.get("grep_search") or su.get("find_by_name") or {}
                        tn_s = "grep_search" if su.get("grep_search") else "find_files"
                        q_s = str(so.get("Query") or so.get("Pattern") or so.get("query") or "")
                        if state in ("DONE", "COMPLETED", ""):
                            record_step(tn_s, {"pattern": q_s, "path": str(so.get("SearchPath") or so.get("SearchDirectory") or ".")}, str(su.get("output") or f"Searched {q_s}"))
                    elif st_type == "tool_call" or su.get("tool_name") or su.get("tool_call") or su.get("tool_result"):
                        tc = su.get("tool_call") if isinstance(su.get("tool_call"), dict) else {}
                        tr = su.get("tool_result") if isinstance(su.get("tool_result"), dict) else {}
                        tname = str(su.get("tool_name") or tc.get("name") or tr.get("name") or su.get("name") or st_type or "tool")
                        targs = su.get("arguments") or tc.get("arguments") or tr.get("arguments") or {}
                        if isinstance(targs, str):
                            try:
                                targs = json.loads(targs)
                            except Exception:
                                targs = {"raw": targs}
                        if state in ("DONE", "COMPLETED") or tr:
                            prev = str(su.get("output") or su.get("result") or tr.get("output") or tr.get("content") or delta or "done")[:2400]
                            record_step(tname, targs if isinstance(targs, dict) else {}, prev)
                        else:
                            push_ev({"type": "tool_start", "step": len(steps_out) + 1, "tool": tname, "args": targs if isinstance(targs, dict) else {}})
                elif ev == "result" and isinstance(obj.get("result"), dict):
                    final_res = obj["result"]

            err_txt = ""
            if proc.stderr is not None:
                err_txt = proc.stderr.read().strip()
                proc.stderr.close()
            if proc.stdout is not None:
                proc.stdout.close()
            rc = proc.wait()
            raw_resp = str(final_res.get("response") or "".join(agg_text)).strip()
            status_str = str(final_res.get("status") or ("OK" if rc == 0 else "ERROR"))
            usage = final_res.get("usage") if isinstance(final_res.get("usage"), dict) else {}
            tin = int(usage.get("input_tokens") or usage.get("prompt_tokens") or 0)
            tout = int(usage.get("output_tokens") or usage.get("completion_tokens") or 0)
            dur_ms = int(float(final_res.get("duration_seconds") or 0) * 1000)
            err_msg = str(final_res.get("error") or (""))
            if not raw_resp and rc != 0 and not err_msg:
                err_msg = err_txt or f"agy exited with code {rc}"
            return {
                "ok": status_str != "ERROR" and (rc == 0 or bool(raw_resp)),
                "status": status_str,
                "content": strip_thinking(raw_resp) or ("Stopped by user" if job.get("stopped") else ""),
                "thought_text": "".join(agg_thought).strip()[:4000],
                "thought_ms": dur_ms,
                "tokens_in": tin,
                "tokens_out": tout,
                "steps": steps_out,
                "edited_files": edited_files,
                "conversation_id": str(final_res.get("conversation_id") or conv_id),
                "model": job.get("model") or "gemini-4-hydrogen-xhigh",
                "error": err_msg,
            }

        try:
            res = exec_once(cmd)
            if not job.get("stopped") and not res.get("ok") and is_stale_conv_err(f"{res.get('error', '')} {res.get('content', '')}"):
                retry_cmd, removed = strip_conv_flag(cmd)
                if removed:
                    push_ev({"type": "notice", "text": "Previous remote session expired — continuing fresh on Antigravity..."})
                    res = exec_once(retry_cmd)
            job["result"] = res
        except Exception as exc:
            job["result"] = {"ok": False, "error": str(exc), "content": "", "steps": []}
        finally:
            cond = job.get("_cond")
            if cond is not None:
                with cond:
                    job["done"] = True
                    job["proc"] = None
                    job["pid"] = 0
                    cond.notify_all()
            else:
                job["done"] = True
                job["proc"] = None
                job["pid"] = 0
            self._persist_job(job_id)

    def sync_mcp_config(
        self,
        db: Any = None,
        vault: Any = None,
        extra_mcps: list[dict[str, Any]] | None = None,
        bridge_url: str = "",
    ) -> list[str]:
        entries: list[dict[str, Any]] = list(extra_mcps or [])
        if db is not None and not entries:
            try:
                for m in db.list_mcp_servers():
                    if not m.get("enabled") or m.get("transport") == "builtin":
                        continue
                    sid = str(m.get("id") or "")
                    tok = ""
                    if vault is not None:
                        tok = (
                            (vault.get_platform_secret(f"mcp:{sid}") or {}).get("token")
                            or (vault.get_oauth_token(sid) or {}).get("access_token")
                            or (vault.get_platform_secret(sid) or {}).get("token")
                            or ""
                        )
                    tr_m = str(m.get("transport") or "http").lower()
                    auth_m = str(m.get("auth_type") or "none").lower()
                    if not tok and tr_m == "http" and auth_m != "none":
                        continue
                    if tok or auth_m == "none" or sid.startswith("mcp_"):
                        entries.append({
                            "id": sid,
                            "transport": m.get("transport", "http"),
                            "command_or_url": m.get("command_or_url", ""),
                            "auth_type": auth_m,
                            "token": tok,
                        })
                    if len(entries) >= 48:
                        break
            except Exception:
                pass
        return sync_agy_mcp_config(home=self.home, mcp_entries=entries, bridge_url=bridge_url)

    def start_job(
        self,
        prompt: str,
        cwd: str = "",
        model: str = "",
        effort: str = "",
        conversation_id: str = "",
        extra_mcps: list[dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        agy_bin = find_agy_binary()
        if not agy_bin:
            return {"ok": False, "error": "agy CLI not installed"}
        if not self.is_signed_in():
            return {"ok": False, "error": "Antigravity not signed in. Open Account & CLI -> Google Sign-In."}
        self.sync_mcp_config(extra_mcps=extra_mcps)
        clean_mod = (model or "gemini-4-hydrogen-xhigh").strip()
        if clean_mod in ("auto", "default"):
            clean_mod = "gemini-4-hydrogen-xhigh"
        cmd = [agy_bin, "--no-server", "-p", prompt, "--output-format", "stream-json", "--mode", "accept-edits", "--dangerously-skip-permissions", "--model", clean_mod]
        has_model_tier = any(clean_mod.lower().endswith(sfx) for sfx in ("-xhigh", "-high", "-medium", "-low", "-max"))
        if not has_model_tier and effort and effort.strip() in ("low", "medium", "high", "xhigh", "max"):
            cmd.extend(["--effort", effort.strip()])
        if conversation_id and conversation_id.strip():
            cmd.extend(["--conversation", conversation_id.strip()])
        jid = "agy-" + uuid.uuid4().hex[:10]
        self._jobs[jid] = {
            "id": jid,
            "model": clean_mod,
            "events": [],
            "done": False,
            "stopped": False,
            "pid": 0,
            "proc": None,
            "result": None,
            "conversation_id": conversation_id or "",
            "_cond": threading.Condition(),
        }
        self._persist_job(jid)
        # Bound kept jobs so long sessions never accumulate memory
        if len(self._jobs) > 24:
            for k in list(self._jobs.keys())[:-12]:
                if self._jobs[k].get("done"):
                    self._jobs.pop(k, None)
        t = threading.Thread(target=self._run_job_worker, args=(jid, cmd, cwd or str(self.home)), daemon=True)
        t.start()
        return {"ok": True, "job_id": jid, "model": clean_mod}

    def get_job(self, job_id: str, since: int = 0, wait_ms: int = 0) -> dict[str, Any]:
        job = self._jobs.get(job_id)
        if not job:
            disk = self._load_job_disk(job_id)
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
                "job_id": job_id,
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
        with self.lock:
            evs = list(job["events"][since:])
            next_idx = since + len(evs)
            done = bool(job["done"])
        res = job["result"] if done else None
        out: dict[str, Any] = {
            "ok": True,
            "job_id": job_id,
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

    def stop_job(self, job_id: str) -> dict[str, Any]:
        job = self._jobs.get(job_id)
        if not job:
            return {"ok": False, "error": "Job not found"}
        job["stopped"] = True
        p = job.get("proc")
        if p is not None:
            try:
                p.terminate()
            except Exception:
                pass
        return {"ok": True}

    def run_sync(
        self,
        prompt: str,
        cwd: str = "",
        model: str = "",
        effort: str = "",
        conversation_id: str = "",
        on_event: Callable[[dict[str, Any]], None] | None = None,
    ) -> dict[str, Any]:
        st = self.start_job(prompt, cwd=cwd, model=model, effort=effort, conversation_id=conversation_id)
        if not st.get("ok"):
            return st
        jid = st["job_id"]
        since = 0
        while True:
            poll = self.get_job(jid, since=since)
            if not poll.get("ok"):
                return poll
            for ev in poll.get("events", []):
                if on_event:
                    try:
                        on_event(ev)
                    except Exception:
                        pass
            since = int(poll.get("next_since", since))
            if poll.get("done"):
                return poll.get("result") or {"ok": False, "error": "No result"}
            time.sleep(0.25)
