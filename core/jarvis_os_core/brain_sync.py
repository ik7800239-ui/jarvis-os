"""Day-1 Brain, Memory, Skills & Workspace Sync Importer ("Wahin Se Start Kare")."""

from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any

from .db import JarvisDatabase
from .oauth import import_local_cli_oauth
from .vault import SecretVault


def sync_brain(
    db: JarvisDatabase,
    vault: SecretVault,
    import_local_tokens: bool = False,
) -> dict[str, Any]:
    """Sync user's existing local memories, skills catalog, and projects into JarvisOS."""
    home = Path.home()
    report: dict[str, Any] = {
        "memories_imported": 0,
        "skills_indexed": 0,
        "projects_indexed": [],
        "oauth_imported": [],
        "platforms_imported": [],
    }

    # 1. Import Markdown memories from ~/.antigem/memory/
    mem_root = home / ".antigem" / "memory"
    for scope_dir_name, scope_val in (("global", "global"), ("projects", "project")):
        sdir = mem_root / scope_dir_name
        if not sdir.is_dir():
            continue
        for md in sdir.rglob("*.md"):
            try:
                content = md.read_text(encoding="utf-8", errors="replace").strip()
                if not content:
                    continue
                proj_name = "" if scope_val == "global" else md.parent.name
                db.save_memory(
                    title=md.stem,
                    content=content[:4000],
                    scope=scope_val,
                    project_name=proj_name,
                    mode="always",
                )
                report["memories_imported"] += 1
            except Exception:
                continue

    # 2. Index active projects under ~/projects/
    proj_root = home / "projects"
    if proj_root.is_dir():
        names = sorted(p.name for p in proj_root.iterdir() if p.is_dir() and not p.name.startswith("."))
        report["projects_indexed"] = names
        db.save_memory(
            title="active_workspace_projects",
            content=f"Workspace folder: {proj_root}. Active projects: {', '.join(names)}.",
            scope="global",
            mode="always",
        )
        report["memories_imported"] += 1

    # 3. Index installed SKILL.md library (~/.agents/skills/)
    skills_dir = home / ".agents" / "skills"
    if skills_dir.is_dir():
        skill_names = sorted(p.name for p in skills_dir.iterdir() if p.is_dir() and (p / "SKILL.md").exists())
        report["skills_indexed"] = len(skill_names)
        if skill_names:
            db.save_memory(
                title="installed_skills_catalog",
                content=f"{len(skill_names)} skills available under {skills_dir}: {', '.join(skill_names[:40])}...",
                scope="global",
                mode="passive",
            )

    # 4. Seed Developer Identity & Ongoing Project State cleanly (zero hardcoded secrets)
    db.save_memory(
        title="developer_profile",
        content=(
            "Developer & Owner: Israil (GitHub: ik7800239-ui). "
            "Preferred language: Hinglish/Hindi natural Bhai persona. "
            "Core Android app: JARVIS AI — CineForge 3D (com.example.jarvis v6.3.0, GitHub Pages + itch.io). "
            "Always verify builds before claiming success and keep UI/ad reporting strictly truthful."
        ),
        scope="global",
        mode="always",
    )

    # 5. Optional local token/config import ONLY when triggered locally by user on their device
    report["oauth_imported"] = import_local_cli_oauth(vault)
    if import_local_tokens:
        jc_data = home / "projects" / "jarvis-core" / "data"
        token_files = {
            "deploy_tokens.json": ("github", {"githubToken": "token"}, "vercel", {"vercelToken": "token"}),
            "itchio_keys.json": ("itchio", {"apiKey": "api_key"}),
            "applovin_keys.json": ("applovin", {"reportKey": "report_key", "eventKey": "event_key"}),
            "levelplay_keys.json": ("levelplay", {"accessKey": "access_key", "secretKey": "secret_key", "refreshToken": "refresh_token"}),
        }
        for fname, spec in token_files.items():
            fpath = jc_data / fname
            if not fpath.is_file():
                continue
            try:
                raw = json.loads(fpath.read_text(encoding="utf-8"))
                if fname == "deploy_tokens.json":
                    if raw.get("githubToken"):
                        vault.set_platform_secret("github", {"token": str(raw["githubToken"])})
                        report["platforms_imported"].append("github")
                    if raw.get("vercelToken"):
                        vault.set_platform_secret("vercel", {"token": str(raw["vercelToken"])})
                        report["platforms_imported"].append("vercel")
                else:
                    plat_name, mapping = spec[0], spec[1]
                    vals = {out_k: str(raw[in_k]) for in_k, out_k in mapping.items() if raw.get(in_k)}
                    if vals:
                        vault.set_platform_secret(str(plat_name), vals)
                        report["platforms_imported"].append(str(plat_name))
            except Exception:
                continue

        # Import Gemini/Groq BYOK keys if configured in jarvis-core settings.json
        settings_path = jc_data / "settings.json"
        if settings_path.is_file():
            try:
                js = json.loads(settings_path.read_text(encoding="utf-8"))
                g_keys = js.get("geminiApiKeys") or ([js["geminiApiKey"]] if js.get("geminiApiKey") else [])
                q_keys = js.get("groqApiKeys") or ([js["groqApiKey"]] if js.get("groqApiKey") else [])
                if g_keys:
                    vault.set_provider_keys("gemini", [str(k) for k in g_keys])
                    report["platforms_imported"].append("gemini_keys")
                if q_keys:
                    vault.set_provider_keys("groq", [str(k) for k in q_keys])
                    report["platforms_imported"].append("groq_keys")
            except Exception:
                pass

    return report


def export_backup_archive(db: JarvisDatabase, vault: SecretVault, dest_dir: Path | str) -> Path:
    """Create a portable JSON backup bundle (excluding raw secrets unless encrypted vault copied)."""
    out_dir = Path(dest_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    snap = {
        "settings": db.get_all_settings(),
        "threads": db.list_threads(),
        "memories": db.list_memories(),
        "notes": db.list_notes(),
        "providers": db.list_providers(),
        "mcp_servers": db.list_mcp_servers(),
        "vault_masked": vault.list_masked_summary(),
    }
    target = out_dir / "jarvis_os_backup.json"
    target.write_text(json.dumps(snap, indent=2, ensure_ascii=False), encoding="utf-8")
    return target
