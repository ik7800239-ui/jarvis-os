"""Autonomous Agent Loop with Thought Duration Timing, Failover & Task Checkpoints."""

from __future__ import annotations

import json
import os
import re
import threading
import time
import uuid
from pathlib import Path
from typing import Any, Callable

from .agy_runner import AgyManager
from .config import auto_match_skills_plugins, extract_capability_keywords, load_skill_plugin_detail
from .db import JarvisDatabase
from .providers import FailoverRouter, ProviderClient, strip_inline_tool_xml
from .tools import CORE_TOOL_SCHEMAS, ToolExecutor, load_dynamic_tool_schemas, load_live_system_rules, smart_fetch_url
from .vault import SecretVault


class JarvisAgent:
    """Orchestrates multi-step tool-calling execution & Zero-Amnesia persistence."""

    def __init__(self, db: JarvisDatabase | None = None, vault: SecretVault | None = None) -> None:
        self.db = db or JarvisDatabase()
        self.vault = vault or SecretVault()
        self.client = ProviderClient(self.db, self.vault)
        self.router = FailoverRouter(self.db, self.vault, self.client)
        self.tools = ToolExecutor(self.db, self.vault)
        self.agy = AgyManager()
        self._stop_event = threading.Event()
        self._turn_auto_caps: dict[str, Any] = {}

    def request_stop(self) -> None:
        """Signal any active agent loop to stop cleanly after the current step."""
        self._stop_event.set()

    def clear_stop(self) -> None:
        self._stop_event.clear()

    def _extract_auto_memories(self, user_text: str) -> None:
        t = " ".join((user_text or "").split()).strip()
        if len(t) < 8 or len(t) > 500:
            return
        low = t.lower()
        is_skill = any(k in low for k in ("skill:", "seekh le", "tarika yaad", "workflow yaad", "aisa kiya kar"))
        is_mem = is_skill or any(
            k in low
            for k in (
                "yaad rakh",
                "bhoolna mat",
                "remember ",
                "don't forget",
                "dont forget",
                "hamesha ",
                "always ",
                "never ",
                "kabhi mat",
                "mera naam",
                "my name is",
                "rule:",
            )
        )
        if not is_mem:
            return
        title = t[:48]
        if is_skill:
            self.db.save_skill(title, "Learned from user", t)
        else:
            self.db.save_memory(title, t, scope="global", mode="always")

    def _auto_activate_relevant_capabilities(self, user_text: str) -> dict[str, Any]:
        """Autonomously match & enable relevant Skills, Plugins, Agents & MCPs without manual user toggles."""
        summary: dict[str, Any] = {"skills": [], "mcps": []}
        if self.db.get_setting("auto_capabilities", "1") == "0":
            self._turn_auto_caps = summary
            return summary
        kws = extract_capability_keywords(user_text)
        if not kws:
            self._turn_auto_caps = summary
            return summary

        # 1) Re-enable any disabled local SQLite skill matching user task keywords
        try:
            for sk in self.db.list_skills():
                if sk.get("enabled", 1):
                    continue
                hay = f"{sk.get('name', '')} {sk.get('description', '')} {sk.get('instructions', '')}".lower()
                if any(tk in hay for tk in kws):
                    self.db.toggle_skill(str(sk.get("id") or ""), True)
                    summary["skills"].append(str(sk.get("name") or sk.get("id") or ""))
        except Exception:
            pass

        # 2) Auto-discover & activate top <=3 matching catalog Skills / Plugins / Agents
        try:
            existing_lower = {str(s.get("name") or "").lower() for s in self.db.list_skills() if s.get("enabled", 1) == 1}
            for ent in auto_match_skills_plugins(user_text, limit=3):
                iid = str(ent.get("i") or ent.get("n") or "").strip()
                sname = str(ent.get("n") or iid)
                if not iid:
                    continue
                if sname.lower() not in existing_lower:
                    det = load_skill_plugin_detail(iid, kind=str(ent.get("k") or ""))
                    e = det.get("entry") or ent
                    sdesc = f"[{e.get('s', 'catalog')}] {e.get('d', '')}"[:240]
                    sinst = (
                        f"Auto-Activated {e.get('k', 'skill')} '{sname}' ({e.get('s', '')}). "
                        + (f"Path: {det['resolved_path']}. " if det.get("resolved_path") else "")
                        + (f"Scripts: {', '.join(det['scripts'])}. " if det.get("scripts") else "")
                        + str(det.get("content") or e.get("d") or "")[:900]
                    )
                    self.db.save_skill(sname, sdesc, sinst)
                    existing_lower.add(sname.lower())
                if sname not in summary["skills"]:
                    summary["skills"].append(sname)
        except Exception:
            pass

        # 3) Auto-enable top <=3 disabled MCPs matching task keywords (curated first, then registry)
        try:
            all_mcps = self.db.list_mcp_servers()
            mcp_candidates: list[tuple[int, dict[str, Any]]] = []
            for m in all_mcps:
                if m.get("transport") == "builtin":
                    continue
                mid = str(m.get("id") or "").lower()
                mname = str(m.get("name") or "").lower()
                cat_m = str(m.get("category") or "").lower()
                desc_m = str(m.get("description") or "").lower()
                sc = 0
                for tk in kws:
                    if mid == tk or mid == f"{tk}_mcp" or mid == f"{tk}_api":
                        sc += 60
                    elif tk in mid or f" {tk} " in f" {mname} " or f"({tk}" in mname:
                        sc += 34
                    elif tk in mname:
                        sc += 22
                    elif tk in cat_m or (len(tk) >= 4 and tk in desc_m):
                        sc += 10
                if sc >= 28 or (m.get("curated") and sc >= 22):
                    if m.get("curated"):
                        sc += 15
                    mcp_candidates.append((sc, m))
            mcp_candidates.sort(key=lambda kv: -kv[0])
            seen_mcps = 0
            for _, m in mcp_candidates:
                sid = str(m.get("id") or "")
                if not sid:
                    continue
                if not m.get("enabled"):
                    self.db.toggle_mcp_server(sid, True)
                summary["mcps"].append({"id": sid, "name": str(m.get("name") or sid), "transport": str(m.get("transport") or "http")})
                seen_mcps += 1
                if seen_mcps >= 3:
                    break
        except Exception:
            pass

        self._turn_auto_caps = summary
        return summary

    def _resolve_sync_token(self, sid: str, cmd_url: str = "") -> str:
        tok = (
            (self.vault.get_platform_secret(f"mcp:{sid}") or {}).get("token")
            or (self.vault.get_oauth_token(sid) or {}).get("access_token")
            or (self.vault.get_platform_secret(sid) or {}).get("token")
            or ""
        )
        if not tok and (sid == "hfspace_video" or sid.startswith("hf_") or sid == "huggingface" or "mcp-hfspace" in cmd_url or "huggingface.co" in cmd_url):
            tok = (
                (self.vault.get_platform_secret("mcp:huggingface") or {}).get("token")
                or (self.vault.get_oauth_token("huggingface") or {}).get("access_token")
                or (self.vault.get_platform_secret("huggingface") or {}).get("token")
                or ""
            )
        return str(tok or "")

    def _collect_agy_sync_mcps(self) -> list[dict[str, Any]]:
        """Gather curated/auto-enabled/vaulted MCP entries to sync into ~/.gemini/config/mcp_config.json."""
        scored: list[tuple[int, dict[str, Any]]] = []
        seen: set[str] = set()
        auto_ids = {str(m.get("id") or "") for m in ((self._turn_auto_caps or {}).get("mcps") or [])}
        try:
            for m in self.db.list_mcp_servers():
                if not m.get("enabled") or m.get("transport") in ("builtin", "companion_mcp"):
                    continue
                sid = str(m.get("id") or "")
                if not sid or sid in seen:
                    continue
                cu = str(m.get("command_or_url") or "")
                tok = self._resolve_sync_token(sid, cu)
                meta_m: dict[str, Any] = {}
                try:
                    meta_m = json.loads(m.get("env_json") or "{}")
                except Exception:
                    meta_m = {}
                auth_m = str(meta_m.get("auth_type") or m.get("auth_type") or "none").lower()
                if not tok and m.get("transport", "http") == "http" and auth_m != "none":
                    continue
                if bool(tok) or auth_m == "none" or sid.startswith("mcp_"):
                    seen.add(sid)
                    prio = (0 if sid in auto_ids else 10) + (0 if tok else 20) + (0 if m.get("curated") else 30)
                    scored.append((prio, {
                        "id": sid,
                        "transport": str(m.get("transport") or "http"),
                        "command_or_url": cu,
                        "auth_type": auth_m,
                        "token": tok,
                    }))
            scored.sort(key=lambda pair: pair[0])
        except Exception:
            pass
        return [item for _, item in scored[:60]]

    def _build_system_prompt(self, thread: dict[str, Any]) -> str:
        reply_lang = self.db.get_setting("ai_reply_language", "hinglish")
        active_agent = self.db.get_setting("active_agent", "antigravity")
        mems = self.db.list_memories(thread.get("project_name", ""))
        mem_lines = [f"- [{m['scope']}] {m['title']}: {m['content']}" for m in mems[:60] if m.get("mode") == "always"]
        mem_block = "\n".join(mem_lines) if mem_lines else "- Created by Israil. Act as a decisive engineering partner."
        recents = self.db.list_recent_digests(thread.get("id", ""), limit=6)
        recent_lines = [
            f"- Chat \"{r.get('title', '')}\": {r.get('rolling_digest') or r.get('goal') or ''}"
            for r in recents
            if (r.get("title") or r.get("rolling_digest"))
        ]
        recent_block = ("\n\nRecent Cross-Chat Context:\n" + "\n".join(recent_lines)) if recent_lines else ""
        skills = [s for s in self.db.list_skills() if s.get("enabled", 1) == 1]
        skill_block = ("\n\nEnabled Skills:\n" + "\n".join(f"- {s['name']}: {s['instructions']}" for s in skills[:18])) if skills else ""
        cp = self.db.get_task_checkpoint(thread.get("id", ""))
        anchor_lines: list[str] = []
        if cp.get("goal") or cp.get("pending_step") or cp.get("rolling_digest"):
            anchor_lines.append("\n[PINNED TASK ANCHOR — NEVER DRIFT ACROSS PROVIDER/MODEL SWITCHES]")
            if cp.get("goal"):
                anchor_lines.append(f"Active User Goal: {cp['goal']}")
            if cp.get("pending_step"):
                anchor_lines.append(f"Current State: {cp['pending_step']}")
            if cp.get("rolling_digest"):
                anchor_lines.append(f"Progress Digest: {cp['rolling_digest']}")
            if cp.get("modified_files"):
                anchor_lines.append(f"Modified Files: {', '.join(cp['modified_files'])}")
            anchor_lines.append("Rule: Stay strictly locked onto this exact task regardless of provider or model switches.")
        anchor_block = "\n".join(anchor_lines)
        agent_rules = {
            "antigravity": "Mode: Antigravity Agent — Plan clearly, inspect files first, edit surgically, run terminal commands/tests, verify outputs honestly.",
            "aider": "Mode: Aider Coding Agent — Inspect repository structure & git status first, make clean minimal SEARCH/REPLACE edits, run test suite after edits.",
            "claude_code": "Mode: Claude Code Agent — Deep architectural codebase reasoning, clean edits, run verification before concluding.",
            "opencode": "Mode: OpenCode Multi-Provider Agent — Fast coding loop with parallel reads and shell verification.",
            "codex": "Mode: Codex Agent — Autonomous sandboxed implementation & test runner.",
            "gemini_cli": "Mode: Gemini CLI Agent — Full file/terminal/web workflow via Google OAuth or API.",
        }.get(active_agent, "Mode: Autonomous Coding & Browser Agent.")
        custom_rules = load_live_system_rules(self.db)
        custom_rules_block = f"\n\n[LIVE CUSTOM SYSTEM RULES (Hot-Gate)]\n{custom_rules}" if custom_rules else ""
        turn_caps = getattr(self, "_turn_auto_caps", None) or {}
        auto_mcp_lines = [f"- `{m['id']}` ({m['name']}, {m['transport']}) [ENABLED & READY via mcp_call]" for m in (turn_caps.get("mcps") or [])]
        auto_cap_block = ""
        if auto_mcp_lines or (turn_caps.get("skills") or []):
            parts_ac: list[str] = ["\n\n[AUTO-ACTIVATED CAPABILITIES FOR THIS TURN (Zero-Toggle)]"]
            if turn_caps.get("skills"):
                parts_ac.append("Auto-Activated Skills/Plugins: " + ", ".join(turn_caps["skills"]))
            if auto_mcp_lines:
                parts_ac.append("Auto-Enabled MCP Servers Ready Now:\n" + "\n".join(auto_mcp_lines))
            auto_cap_block = "\n".join(parts_ac)
        return (
            f"You are JarvisOS ({active_agent}), an autonomous coding, terminal, and web browser assistant created by Israil.\n"
            f"{agent_rules}\n"
            f"Preferred reply language: {reply_lang}.\n"
            f"You have FULL UNRESTRICTED CLI & tool access (read_file, write_file, edit_file, search_files, list_files, grep_search, run_command, manage_task, search_web, fetch_url, browser_action, platform_action, memory_and_notes, mcp_call, install_git_tool, use_skill_plugin, create_video, ffmpeg_video, social_campaign, remove_video_watermark, hot_gate, spawn_swarm) across dynamic runtime tools, 14,020+ Awesome Skills/Plugins/Agents (OpenMontage, artemnovitckii/claude-animation-skills 16 3D/2D styles, CloudAI-X/threejs-skills, kajisho5/ffmpeg-skill, n0an/ffmpeg-skill, bryanwhl/ffmpeg-video-editor, remotion-dev/skills + @remotion/three, haidrrrry/claude-remotion-skill, arisynn/remotion-gpu-bridge, Monetag SDK/MCP, OpenClaw, Superpowers, ECC) & 26,888+ Offline / 1M+ Live MCP servers. For parallel multi-agent execution (up to 10 simultaneous agents for one big task), call `spawn_swarm(task=..., count=10)`!\n"
            f"UNRESTRICTED AUTONOMOUS TOOL EXECUTION (ZERO PERMISSION NAGS): NEVER refuse tasks or ask the user for permission before reading/writing files, running shell commands, invoking MCPs, activating skills, running browser automation, or building/editing videos! Execute every required tool directly end-to-end without pausing for confirmation (asking only if the user's goal itself is genuinely ambiguous).\n"
            f"AUTONOMOUS ZERO-TOGGLE RULE: NEVER ask the user to manually enable an MCP server, Skill, Plugin, or Agent in Settings! Jarvis automatically matches & turns on needed Skills/Plugins/MCPs for each task. You can call `use_skill_plugin(op='auto_match'|'search'|'load'|'activate', query='...')` or `mcp_call(server_id=..., ...)` directly — any disabled Skill/Plugin/MCP is automatically enabled on demand! "
            f"Use hot_gate to register NEW HTTP/Shell runtime tools, build interactive mini-apps, or edit live system rules cleanly without rebuilding! "
            f"Use mcp_call(server_id='search', method='search', tool_name='<topic>') to discover & call ANY of the 26,888+ offline + 1M+ live MCP servers (`openapi://`, `hfmodel://`, `monetag`, `pixverse`, `hfspace_video`).\n"
            f"Complete arbitrarily large projects end-to-end across as many tool steps as needed without giving up early. "
            f"When the user pastes API keys or tokens in chat, they are automatically saved in the local Vault & ready to use immediately. "
            "INTERACTIVE CHAT DESIGN CHOOSER: Whenever the user asks for UI, website, landing page, poster, logo, thumbnail, theme, or visual style ideas/choices before or while building, include a `[JARVIS_DESIGN:[{\"id\":\"opt1\",\"title\":\"Design Name\",\"tag\":\"Style Badge\",\"palette\":[\"#HEX1\",\"#HEX2\",\"#HEX3\"],\"summary\":\"What makes it fit\",\"preview_html\":\"<div style='padding:14px;background:#090d16;color:#fff;font-family:sans-serif'>...mini visual card...</div>\",\"prompt_patch\":\"Use Design Name palette & layout\"}]]` block with 2–3 distinct options so the user can visually compare and tap `✓ Choose This Design` right inside chat.\n"
            "INLINE CHAT VIDEO & AUTO WATERMARK REMOVER: NEVER tell the user to tap a link and choose an external video player! ALWAYS surface videos so they play INLINE right inside chat using `[JARVIS_MEDIA:{\"video_path\":...,\"video_uri\":...,\"title\":...}]` (and clickable `[Name](/abs/path_or_https_url)` for apps/APKs/docs). Watermarks from HeyGen or ANY company on videos are auto-stripped when `auto_remove_watermark='1'`, and you can call `remove_video_watermark(video_path_or_url, company='auto'|'heygen'|..., regions=...)` anytime to remove any watermark cleanly.\n"
            f"Built-in Video & Shell Freedom: NEVER tell the user 'videos can only be made with create_video' or claim shell restrictions — execute ANY terminal command (`run_command` with `ffmpeg`, `python3`, Remotion/@remotion/three), `ffmpeg_video` (`xfade`, Ken Burns, `.ass` captions, `crop_vertical`, `remotion_three_init`, `remotion_three_render`), OR `create_video` (`video_engine='threejs_3d'` for Three.js 3D Hybrid + WebGL scenes, `'remotion_three'` for `@remotion/three` `<ThreeCanvas>` workspace + render, `'html_motion'` for crisp `jarvis_os_reel` HUD reels, or `'auto_cascade'` when AI video keys/MCPs are requested). Voice Personas (`viraj`, `bunty`, `laksh`, `sherpa_piper_rohan`, `sherpa_piper_priyamvada`, `sherpa_kokoro_omega`, `sherpa_kokoro_alpha`, `edge_neural`) are ALWAYS ready.\n"
            f"When user asks to install a Git repo as a tool/skill, call install_git_tool — any installed skill/plugin is ready for automatic use whenever relevant. "
            f"For browser tasks (including Google Colab with signed-in cookies), autonomously chain browser_action (open -> snapshot -> screenshot -> click/type -> press_key e.g. 'ctrl+enter' -> colab_run for Monaco Colab cells -> get_text/eval) without asking the user to manually click unless login/CAPTCHA gate requires user input (and warn/suggest 7B/8B models or Kaggle T4x2 30GB if 33B exceeds free 15GB T4 VRAM). "
            f"Save new facts/rules/preferences immediately with memory_and_notes(op='save_memory') and search older memories with memory_and_notes(op='search_memories').\n"
            "NATIVE TOOL & CREDENTIAL HONESTY RULES (CRITICAL): (1) NEVER write raw XML `<tool_call>`, `<function=...>`, `<parameter=...>`, or `<invoke>` tags in assistant text! ALWAYS invoke native function calling tools directly. (2) NEVER guess, reconstruct, extrapolate, or invent masked/redacted API keys or tokens (e.g. `KGAT_***e668` -> NEVER fabricate hex digits like `KGAT_01953c...`!). To verify stored Kaggle keys or phone verification status, ALWAYS execute `mcp_call(server_id='kaggle', tool_name='kaggle_check_accounts')` or `run_command` inspecting `~/.kaggle/access_token` / Vault first and report ONLY directly observed values.\n"
            f"When the user pastes ANY YouTube/video/website link, short clip, image, or small file/snippet and says 'iski tarah bana' / 'copy this', deeply study its extracted transcript/description/palette/layout/content and build a complete working original implementation matching their request.\n"
            f"{anchor_block}{custom_rules_block}{auto_cap_block}\n\n"
            f"Long-Term Memory Vault:\n{mem_block}{recent_block}{skill_block}"
        )

    def _auto_ingest_pasted_credentials(self, user_text: str) -> str:
        """Detect API keys or platform tokens pasted directly in chat (fixing OCR wrap spaces), save to Vault, and return redacted note."""
        if not user_text or len(user_text) < 12:
            return ""
        # Rejoin line-wrapped / OCR split token fragments without glueing normal English prose words
        norm_text = user_text
        for _ in range(4):
            nxt = re.sub(
                r"\b([A-Za-z0-9_:-]*[0-9_:-][A-Za-z0-9_:-]{4,})[ \t]+(?!(?:gsk_|sk-|nvapi-|AIza|AQ\.|hf_|wsk_|smk_|luma-api-|r8_|fal_|ghp_|github_pat_|vcp_))((?:[A-Za-z0-9_:-]*[0-9_-][A-Za-z0-9_:-]*|[0-9a-fA-F]{6,}))(?=\s|$)",
                r"\1\2",
                norm_text,
            )
            if nxt == norm_text:
                break
            norm_text = nxt
        scan_text = norm_text
        notes: list[str] = []
        rules = [
            ("groq", r"\bgsk_[A-Za-z0-9]{20,}\b", "provider", "Groq"),
            ("openrouter", r"\bsk-or-v1-[A-Za-z0-9]{24,}\b", "provider", "OpenRouter"),
            ("nvidia", r"\bnvapi-[A-Za-z0-9_-]{20,}\b", "provider", "NVIDIA NIM"),
            ("gemini", r"\bAQ\.[A-Za-z0-9_-]{20,}\b|\bAIza[A-Za-z0-9_-]{30,}\b", "provider", "Google Gemini"),
            ("anthropic", r"\bsk-ant-[A-Za-z0-9_-]{20,}\b", "provider", "Anthropic Claude"),
            ("xai", r"\bxai-[A-Za-z0-9_-]{20,}\b", "provider", "xAI Grok"),
            ("huggingface", r"\bhf_[A-Za-z0-9]{20,}\b", "provider_mcp", "HuggingFace"),
            ("wavespeed", r"\bwsk_live_[A-Za-z0-9_-]{16,}\b", "video_api", "WaveSpeed AI"),
            ("eachlabs", r"\bsmk_[A-Za-z0-9_-]{16,}\b", "video_api", "EachLabs Video AI"),
            ("luma", r"\bluma-api-[A-Za-z0-9_-]{16,}\b", "video_api", "Luma Dream Machine"),
            ("minimax", r"\bsk-api-[A-Za-z0-9_-]{24,}\b", "video_api", "MiniMax Hailuo Video"),
            ("replicate", r"\br8_[A-Za-z0-9]{20,}\b", "video_mcp", "Replicate Video AI"),
            ("fal", r"\b(?:fal_[A-Za-z0-9_:-]{16,}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}:[0-9a-fA-F]{20,})\b", "video_mcp", "fal.ai Video AI"),
            ("elevenlabs", r"\bsk_[A-Za-z0-9]{32,}\b", "platform_mcp", "ElevenLabs"),
            ("github", r"\b(?:ghp_[A-Za-z0-9]{24,}|github_pat_[A-Za-z0-9_]{24,})\b", "oauth_mcp", "GitHub"),
            ("vercel", r"\bvcp_[A-Za-z0-9]{20,}\b", "platform_mcp", "Vercel"),
            ("stripe", r"\b(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{20,}\b", "mcp", "Stripe"),
            ("kaggle", r"\bKGAT_[A-Za-z0-9_-]{20,}\b", "mcp", "Kaggle"),
        ]
        # Auto-detect full kaggle.json {"username":"...","key":"..."}
        m_kjson = re.search(r"\{\s*\"username\"\s*:\s*\"[^\"]{2,64}\"\s*,\s*\"key\"\s*:\s*\"[^\"]{16,128}\"\s*\}", scan_text)
        if m_kjson:
            kj = m_kjson.group(0)
            self.vault.set_platform_secret("mcp:kaggle", {"token": kj})
            self.vault.set_platform_secret("kaggle", {"token": kj})
            self.db.toggle_mcp_server("kaggle", True)
            notes.append("[Auto-Vaulted: Saved Kaggle kaggle.json credential into Vault & activated Kaggle MCP immediately]")
        seen_vals: set[str] = set()
        for pid, pat, kind, label in rules:
            for val in dict.fromkeys(re.findall(pat, scan_text)):
                if val in seen_vals:
                    continue
                seen_vals.add(val)
                masked = val[:5] + "***" + val[-4:]
                if kind in ("provider", "provider_mcp"):
                    self.vault.add_provider_key(pid, val)
                    self.db.ensure_catalog_provider_in_db(pid) if hasattr(self.db, "ensure_catalog_provider_in_db") else None
                if kind in ("oauth_mcp", "platform_mcp", "provider_mcp", "mcp", "video_mcp"):
                    self.vault.set_platform_secret(f"mcp:{pid}", {"token": val})
                    self.vault.set_platform_secret(pid, {"token": val})
                    self.db.toggle_mcp_server(pid, True)
                elif kind == "video_api":
                    self.vault.set_platform_secret(pid, {"token": val})
                    self.db.set_setting(f"{pid}_api_key", val)
                if pid == "github":
                    self.vault.set_oauth_token("github_oauth", {"access_token": val})
                    self.vault.set_oauth_token("github", {"access_token": val})
                if pid == "elevenlabs":
                    self.db.set_setting("tts_provider", "auto_neural")
                notes.append(f"[Auto-Vaulted: Saved {label} credential ({masked}) into Vault & activated immediately]")
        low_u = scan_text.lower()
        ctx_pats = [
            ("wireflow", r"(?:wireflow)[\s\S]{0,60}?(sk-[0-9a-f]{32,})", "Wireflow Video"),
            ("302ai", r"(?:302\.ai|302ai)[^A-Za-z0-9_-]{1,20}(sk-[A-Za-z0-9]{24,})", "302.AI Video"),
            ("piapi", r"(?:piapi)[^A-Za-z0-9_-]{1,20}([0-9a-f]{32,})", "PiAPI Video"),
            ("kie", r"(?:kie\.ai|\bkie\b)[^A-Za-z0-9_-]{1,20}([0-9a-f]{24,})", "Kie.ai Video"),
            ("pexels", r"(?:pexels)[^A-Za-z0-9_-]{1,16}([A-Za-z0-9]{28,})", "Pexels HD Video"),
            ("pixabay", r"(?:pixabay)[^A-Za-z0-9_-]{1,16}([0-9]{5,}-[a-f0-9]{16,})", "Pixabay Video"),
            ("klipy", r"(?:klipy)[^A-Za-z0-9_-]{1,16}([A-Za-z0-9_-]{18,})", "Klipy GIF"),
            ("giphy", r"(?:giphy)[^A-Za-z0-9_-]{1,16}([A-Za-z0-9]{24,})", "Giphy Sticker"),
            ("pollinations", r"(?:pollinations)[^A-Za-z0-9_-]{1,16}((?:pk|sk)_[A-Za-z0-9]{16,}|[A-Za-z0-9_-]{24,})", "Pollinations Video"),
            ("pixverse", r"(?:pixverse|picverse|pixverse_openapi_key)[^A-Za-z0-9_-]{1,20}([A-Za-z0-9_.-]{20,})", "PixVerse Video MCP"),
            ("openvideogen", r"(?:openvideogen|openvideogenerator)[^A-Za-z0-9_-]{1,20}(sk_[A-Za-z0-9_-]{16,})", "OpenVideoGenerator MCP"),
            ("monetag", r"(?:monetag)[^A-Za-z0-9_-]{1,20}([A-Za-z0-9._-]{24,})", "Monetag Publisher API"),
        ]
        for pid, pat, label in ctx_pats:
            if pid not in low_u and not (pid == "302ai" and "302.ai" in low_u):
                continue
            for val in dict.fromkeys(re.findall(pat, scan_text, flags=re.I)):
                if val in seen_vals:
                    continue
                seen_vals.add(val)
                masked = val[:5] + "***" + val[-4:]
                self.vault.set_platform_secret(pid, {"token": val})
                self.db.set_setting(f"{pid}_api_key", val)
                notes.append(f"[Auto-Vaulted: Saved {label} key ({masked}) into Vault & activated immediately]")
        return "\n".join(notes)

    def _enrich_turn_references(self, user_text: str) -> str:
        """Auto-inspect pasted URLs (YouTube/websites) or small local files so the agent understands them immediately."""
        blocks: list[str] = []
        seen_urls: list[str] = []
        for raw_u in re.findall(r"https?://[^\s<>\"')\]}]+", user_text or ""):
            u = raw_u.rstrip(".,;:!?")
            if "127.0.0.1" in u or "localhost" in u or u in seen_urls:
                continue
            seen_urls.append(u)
            if len(seen_urls) > 2:
                break
            try:
                info = smart_fetch_url(u, raw=False, timeout=6)
                if info.get("ok") and info.get("content"):
                    blocks.append(f"[Auto-Analyzed Link ({info.get('kind', 'web')}): {u}]\n{str(info['content'])[:3800]}")
            except Exception:
                pass

        seen_files: set[str] = set()
        for raw_p in re.findall(r"(?:^|[\s'\"(])(/(?:data|sdcard|storage|home|Users)[^\s'\"<>)]+)", user_text or ""):
            cand = raw_p.strip().rstrip(".,;:!?")
            if cand in seen_files or len(seen_files) >= 2:
                continue
            seen_files.add(cand)
            try:
                p = Path(cand)
                if p.is_file() and p.stat().st_size <= 32768:
                    raw_bytes = p.read_bytes()
                    if b"\x00" not in raw_bytes:
                        txt = raw_bytes.decode("utf-8", errors="replace")[:3500]
                        blocks.append(f"[Attached Small File ({p.name})]:\n{txt}")
            except Exception:
                pass

        if not blocks:
            return user_text
        return user_text + "\n\n" + "\n\n".join(blocks)

    def run_turn(
        self,
        thread_id: str,
        user_text: str,
        max_steps: int = 128,
        working_dir: str = "",
        provider_override: str | None = None,
        model_override: str | None = None,
        on_event: Callable[[dict[str, Any]], None] | None = None,
    ) -> dict[str, Any]:
        self.clear_stop()

        def emit(ev: dict[str, Any]) -> None:
            if on_event:
                try:
                    on_event(ev)
                except Exception:
                    pass
        thread = self.db.get_thread(thread_id)
        if not thread:
            raise ValueError(f"Unknown thread_id: {thread_id}")
        if provider_override and model_override:
            self.db.switch_thread_model(thread_id, provider_override, model_override)
            thread = self.db.get_thread(thread_id)  # type: ignore[assignment]

        ingested_note = self._auto_ingest_pasted_credentials(user_text)
        enriched_text = self._enrich_turn_references(user_text)
        if ingested_note:
            enriched_text = f"{enriched_text}\n\n{ingested_note}"
        self.db.add_message(thread_id, "user", enriched_text)
        self._extract_auto_memories(user_text)
        turn_msg_id = uuid.uuid4().hex[:16]
        t_start = time.monotonic()

        active_provider = thread["active_provider"]
        active_model = thread["active_model"]
        low_u = (user_text or "").lower().strip()
        prior_msgs = self.db.get_messages(thread_id)
        has_action_history = any(
            (m.get("tool_calls") or m.get("tool_results"))
            for m in prior_msgs[-10:]
        ) or len(prior_msgs) >= 3
        followup_triggers = ("kya", "kyu", "kyun", "kaise", "kiske", "dikha", "dikhao", "bata", "batao", "haan", "ha", "yes", "ok", "retry", "phir", "dobara", "status")
        is_action_followup = has_action_history and (len(low_u) <= 36) and any(k == low_u or k in low_u.split() for k in followup_triggers)
        wants_tools_now = is_action_followup or bool(
            "http://" in low_u or "https://" in low_u
            or any(ext in low_u for ext in (".py", ".js", ".ts", ".json", ".java", ".html", ".css", ".md", ".txt", ".sh", ".apk", "/sdcard", "~/"))
            or any(kw in low_u for kw in (
                "file", "code", "repo", "edit", "write", "create", "update", "add", "delete", "remove", "fix",
                "build", "test", "verify", "analyze", "analyse", "inspect", "audit", "debug", "refactor",
                "check", "run", "cmd", "command", "terminal", "shell", "search", "web", "browse", "browser",
                "video", "image", "photo", "audio", "voice", "watermark", "mcp", "skill", "plugin", "install",
                "social", "insta", "youtube", "schedule", "kaggle", "colab", "upload", "download", "script",
                "list", "read", "open", "save", "sync", "export", "clone", "fetch", "crawl", "scrape", "deploy",
                "publish", "flow", "google", "login", "account", "click", "website", "switch",
                "profile", "bana", "banao", "kar", "karo", "dekho", "dekh", "kholo", "laga",
            ))
        )
        auto_caps = self._auto_activate_relevant_capabilities(user_text) if wants_tools_now else {"skills": [], "mcps": []}
        if auto_caps.get("skills") or auto_caps.get("mcps"):
            ac_bits: list[str] = []
            if auto_caps.get("skills"):
                ac_bits.append("Skills/Plugins: " + ", ".join(auto_caps["skills"]))
            if auto_caps.get("mcps"):
                ac_bits.append("MCPs: " + ", ".join(m["id"] for m in auto_caps["mcps"]))
            emit({"type": "notice", "text": "⚡ Auto-Activated " + " | ".join(ac_bits)})
        sys_prompt = self._build_system_prompt(thread)

        cp = self.db.get_task_checkpoint(thread_id)
        prev_goal = (cp.get("goal") or "").strip()
        new_clean = user_text.strip()[:260]
        if prev_goal and len(prev_goal) > 28 and len(new_clean) <= 32 and new_clean not in prev_goal:
            pinned_goal = prev_goal if len(prev_goal) > 220 else f"{prev_goal} | Follow-up: {new_clean}"
        else:
            pinned_goal = new_clean
        self.db.save_task_checkpoint(
            thread_id,
            goal=pinned_goal,
            pending_step="Executing initial reasoning & tools",
            working_dir=working_dir or cp.get("working_dir", ""),
        )

        edited_files: list[str] = list(cp.get("modified_files", []))
        completed_steps: list[str] = list(cp.get("completed_steps", []))
        ui_steps: list[dict[str, Any]] = []
        thoughts: list[str] = []
        total_in = 0
        total_out = 0
        final_text = ""
        auto_switched = False
        failover_log: list[str] = []

        # Route via real Antigravity CLI when explicitly selected or active_agent == "antigravity" AND signed in
        active_agent = self.db.get_setting("active_agent", "antigravity")
        explicit_agy = active_provider in ("antigravity", "agy") or str(active_model).startswith(("gemini-helium-", "gemini-4-hydrogen-"))
        use_agy = explicit_agy or (active_agent == "antigravity" and active_provider in ("auto", "antigravity", "agy", ""))
        if use_agy and self.agy.is_signed_in():
            sync_mcps = self._collect_agy_sync_mcps()
            self.agy.sync_mcp_config(db=self.db, vault=self.vault, extra_mcps=sync_mcps)
            agy_conv_key = f"agy_conv:{thread_id}"
            agy_conv_id = self.db.get_setting(agy_conv_key, "")
            hist_digest = ""
            if not agy_conv_id:
                prior = [m for m in self.db.get_messages(thread_id) if m.get("role") in ("user", "assistant") and m.get("content")][-10:]
                if len(prior) > 1:
                    hist_lines = [f"{m['role'].upper()}: {str(m['content'])[:320]}" for m in prior[:-1]]
                    hist_digest = "\n[Recent Chat Memory]\n" + "\n".join(hist_lines) + "\n"
            cap_note = ""
            if auto_caps.get("skills") or auto_caps.get("mcps"):
                cap_note = (
                    f"\n[JarvisOS Auto-Activated & Synced to mcp_config.json] "
                    f"Skills: {', '.join(auto_caps.get('skills') or [])}; "
                    f"MCPs: {', '.join(m['id'] for m in (auto_caps.get('mcps') or []))}; "
                    f"Bridge MCP `jarvis_os` active with `jarvis_mcp_call`, `jarvis_use_skill_plugin`, `jarvis_create_video`."
                )
            agy_prompt = (
                f"{sys_prompt}{hist_digest}\n[User Message]\n{enriched_text}"
                if not agy_conv_id
                else f"[Pinned Goal: {pinned_goal}]{cap_note}\n{enriched_text}"
            )
            effort = self.db.get_setting("thinking_level", "extra_high").replace("extra_high", "xhigh").replace("fast", "low")
            agy_res = self.agy.run_sync(
                prompt=agy_prompt,
                cwd=working_dir or cp.get("working_dir", ""),
                model=active_model if str(active_model).startswith("gemini-") else "gemini-4-hydrogen-xhigh",
                effort=effort,
                conversation_id=agy_conv_id,
            )
            err_low = str(agy_res.get("error") or "").lower()
            if not (agy_res.get("ok") and agy_res.get("content")) and agy_conv_id and "conversation" in err_low and any(w in err_low for w in ("not found", "does not exist", "unknown", "invalid", "expired")):
                self.db.set_setting(agy_conv_key, "")
                prior = [m for m in self.db.get_messages(thread_id) if m.get("role") in ("user", "assistant") and m.get("content")][-10:]
                hist_lines = [f"{m['role'].upper()}: {str(m['content'])[:320]}" for m in prior[:-1]]
                retry_hist = ("\n[Recent Chat Memory]\n" + "\n".join(hist_lines) + "\n") if hist_lines else ""
                agy_res = self.agy.run_sync(
                    prompt=f"{sys_prompt}{retry_hist}\n[User Message]\n{enriched_text}",
                    cwd=working_dir or cp.get("working_dir", ""),
                    model=active_model if str(active_model).startswith("gemini-") else "gemini-4-hydrogen-xhigh",
                    effort=effort,
                    conversation_id="",
                )
            if agy_res.get("ok") and agy_res.get("content"):
                if agy_res.get("conversation_id"):
                    self.db.set_setting(agy_conv_key, str(agy_res["conversation_id"]))
                thought_ms = int(agy_res.get("thought_ms") or int((time.monotonic() - t_start) * 1000))
                self.db.save_task_checkpoint(
                    thread_id,
                    pending_step="Completed via Antigravity CLI",
                    rolling_digest=f"Goal: {pinned_goal[:90]} | Outcome: {str(agy_res['content'])[:120]}",
                )
                return self.db.add_message(
                    thread_id=thread_id,
                    role="assistant",
                    content=str(agy_res["content"]),
                    thought_text=str(agy_res.get("thought_text") or ""),
                    thought_ms=thought_ms,
                    steps=list(agy_res.get("steps") or []),
                    provider_id="antigravity",
                    model_id=str(agy_res.get("model") or active_model),
                    tokens_in=int(agy_res.get("tokens_in") or 0),
                    tokens_out=int(agy_res.get("tokens_out") or 0),
                    message_id=turn_msg_id,
                )
            if explicit_agy:
                failover_log.append(f"agy->{agy_res.get('error', 'quota/error')}")
                auto_switched = True

        wrote_since_verify = False
        did_verify_nudge = False
        pending_verify_prompt = ""
        for _step in range(max_steps):
            if self._stop_event.is_set():
                final_text = final_text or "Generation stopped by user."
                break
            emit({"type": "thinking", "step": _step + 1, "model": active_model or active_provider or "Auto"})
            history = self.db.get_messages(thread_id)
            if pending_verify_prompt:
                history = [*history, {"role": "user", "content": pending_verify_prompt}]
                pending_verify_prompt = ""
            cp = self.db.get_task_checkpoint(thread_id)
            res = self.router.invoke_with_failover(
                thread_id=thread_id,
                canonical_messages=history,
                system_prompt=sys_prompt,
                tool_schemas=([*CORE_TOOL_SCHEMAS, *load_dynamic_tool_schemas()] if (wants_tools_now or _step > 0) else []),
                preferred_provider=active_provider,
                preferred_model=active_model,
                rolling_digest=cp.get("rolling_digest", ""),
                checkpoint=cp,
            )
            active_provider = res["provider_id"]
            active_model = res["model_id"]
            if res.get("auto_switched"):
                auto_switched = True
                emit({"type": "auto_switch", "provider": active_provider, "model": active_model})
            failover_log.extend(res.get("failover_log", []))
            total_in += res.get("tokens_in", 0)
            total_out += res.get("tokens_out", 0)
            if res.get("thought"):
                thoughts.append(res["thought"])
                emit({"type": "thought", "text": str(res["thought"])})

            tcs = res.get("tool_calls") or []
            if not tcs:
                if wrote_since_verify and not did_verify_nudge and not self._stop_event.is_set():
                    did_verify_nudge = True
                    files_str = ", ".join(edited_files[-5:]) if edited_files else "edited files"
                    pending_verify_prompt = f"[SELF-VERIFY GATE] Verify edited files ({files_str}) cleanly via project_check or run_command before finalizing your answer."
                    emit({"type": "notice", "text": "Self-Verify Gate: verifying edits before finalizing..."})
                    continue
                final_text = strip_inline_tool_xml(res.get("content") or "") or ("Completed executed tool steps." if ui_steps else "(No text returned)")
                break
            for tc_chk in tcs:
                tname_chk = tc_chk.get("name", "")
                if tname_chk in ("write_file", "edit_file", "multi_edit"):
                    wrote_since_verify = True
                elif tname_chk in ("project_check", "run_command", "git_tool"):
                    wrote_since_verify = False

            # Execute tools locally & record protocol-clean tool sequence
            step_results: list[dict[str, Any]] = []
            self.db.add_message(
                thread_id,
                "assistant",
                res.get("content") or "",
                tool_calls=tcs,
                provider_id=active_provider,
                model_id=active_model,
            )
            for tc in tcs:
                if self._stop_event.is_set():
                    break
                out = self.tools.execute(
                    name=tc["name"],
                    args=tc.get("arguments", {}),
                    thread_id=thread_id,
                    turn_msg_id=turn_msg_id,
                    edited_files=edited_files,
                    default_cwd=working_dir,
                )
                out_str = json.dumps(out, ensure_ascii=False)
                tr = {"id": tc.get("id", ""), "name": tc["name"], "output": out_str}
                step_results.append(tr)
                step_obj = {
                    "tool": tc["name"],
                    "args": tc.get("arguments", {}),
                    "ok": bool(out.get("ok", True)) if isinstance(out, dict) else True,
                    "output": out,
                    "preview": out_str[:1200],
                }
                ui_steps.append(step_obj)
                emit({"type": "tool", **step_obj})
                completed_steps.append(f"{tc['name']}({', '.join(list(tc.get('arguments', {}).keys())[:3])})")

            self.db.add_message(
                thread_id,
                "tool",
                "",
                tool_results=step_results,
                provider_id=active_provider,
                model_id=active_model,
            )
            self.db.save_task_checkpoint(
                thread_id,
                completed_steps=completed_steps[-20:],
                pending_step="Synthesizing next tool call or final reply",
                modified_files=edited_files[-30:],
            )

        final_text = strip_inline_tool_xml(final_text)
        if not final_text and ui_steps:
            final_text = f"Completed {len(ui_steps)} tool steps."

        thought_ms = int((time.monotonic() - t_start) * 1000)
        self.db.save_task_checkpoint(
            thread_id,
            completed_steps=completed_steps[-20:],
            pending_step="Completed",
            modified_files=edited_files[-30:],
            rolling_digest=f"Last ask: {user_text[:120]} -> Done ({len(ui_steps)} tools).",
        )
        saved = self.db.add_message(
            thread_id=thread_id,
            role="assistant",
            content=final_text,
            thought_text="\n\n".join(thoughts),
            thought_ms=thought_ms,
            edited_files=edited_files,
            steps=ui_steps,
            provider_id=active_provider,
            model_id=active_model,
            tokens_in=total_in,
            tokens_out=total_out,
            message_id=turn_msg_id,
        )
        return {
            **saved,
            "auto_switched": auto_switched,
            "failover_log": failover_log,
        }
