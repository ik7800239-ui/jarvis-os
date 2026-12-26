"""Day-1 Brain, Memory, Skills & Workspace Sync Importer ("Wahin Se Start Kare")."""

from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any

from .db import JarvisDatabase
from .oauth import detect_local_google_client, import_local_cli_oauth
from .vault import SecretVault


def collect_local_device_bundle(
    db: JarvisDatabase | None = None,
    vault: SecretVault | None = None,
) -> dict[str, Any]:
    """Collect all user-configured API keys, Google JSONs, deploy tokens, and MCPs on this device.

    Strictly runtime/loopback-local (never bundled into public APK/GitHub builds).
    """
    home = Path.home()
    prov_keys: dict[str, list[str]] = {}
    platforms: dict[str, str] = {}
    settings_out: dict[str, str] = {}
    oauth_tokens: dict[str, dict[str, Any]] = {}
    mcp_servers: list[dict[str, Any]] = []
    mcp_tokens: dict[str, str] = {}

    def _add_prov(pid: str, key: str) -> None:
        k = str(key or "").strip()
        if not k:
            return
        cur = prov_keys.setdefault(pid, [])
        if k not in cur:
            cur.append(k)

    # 1. Existing SecretVault (~/.jarvis-os/vault.json)
    if vault is not None:
        for pid in ("gemini", "groq", "openrouter", "nvidia", "openai", "anthropic", "huggingface", "deepseek", "mistral", "vansrouter"):
            for k in vault.get_provider_keys(pid):
                _add_prov(pid, k)
        for pl in ("github", "vercel", "itchio", "monetag", "adsterra", "gumroad", "payhip", "unity_levelplay", "applovin", "firebase", "google_search_console", "google_cloud"):
            ps = vault.get_platform_secret(pl)
            tok = ps.get("token") or ps.get("api_key") or ps.get("access_key") or ps.get("secret") or ""
            if tok:
                platforms[pl] = json.dumps(ps) if len(ps) > 1 else str(tok)
        go_tok = vault.get_oauth_token("google_oauth")
        if go_tok:
            oauth_tokens["google_oauth"] = go_tok

    # 2. ~/.config/<provider>/api_key files
    cfg_root = home / ".config"
    for pid in ("gemini", "groq", "openrouter", "nvidia", "vansrouter", "openai", "anthropic", "huggingface"):
        kp = cfg_root / pid / "api_key"
        if kp.is_file():
            try:
                for line in kp.read_text(encoding="utf-8", errors="replace").splitlines():
                    if line.strip():
                        _add_prov(pid, line.strip())
            except Exception:
                pass

    # 3. ~/projects/jarvis-core/data/* (User's Jarvis AI data store)
    jc_data = home / "projects" / "jarvis-core" / "data"
    if jc_data.is_dir():
        st_path = jc_data / "settings.json"
        if st_path.is_file():
            try:
                js = json.loads(st_path.read_text(encoding="utf-8"))
                for pid, pcfg in (js.get("providers") or {}).items():
                    if isinstance(pcfg, dict) and pcfg.get("apiKey"):
                        _add_prov(str(pid), str(pcfg["apiKey"]))
                for k in (js.get("geminiApiKeys") or ([js["geminiApiKey"]] if js.get("geminiApiKey") else [])):
                    _add_prov("gemini", str(k))
                for k in (js.get("groqApiKeys") or ([js["groqApiKey"]] if js.get("groqApiKey") else [])):
                    _add_prov("groq", str(k))
                yt = (js.get("connectors") or {}).get("youtube") or {}
                if yt.get("accessToken"):
                    oauth_tokens.setdefault("google_oauth", {"access_token": str(yt["accessToken"]), "refresh_token": str(yt.get("refreshToken") or "")})
                vid = js.get("video") or {}
                if isinstance(vid, dict):
                    vid_plat_map = {
                        "hfVideoToken": "huggingface",
                        "wireflowKey": "wireflow",
                        "kieKey": "kie",
                        "wavespeedKey": "wavespeed",
                        "piapiKey": "piapi",
                        "eachlabsKey": "eachlabs",
                        "minimaxKey": "minimax",
                        "ai302Key": "302ai",
                        "lumaKey": "luma",
                        "pexelsKey": "pexels",
                        "pixabayKey": "pixabay",
                        "klipyKey": "klipy",
                        "giphyKey": "giphy",
                        "falKey": "fal",
                        "replicateKey": "replicate",
                        "pollinationsKey": "pollinations",
                        "customVideoKey": "custom_video",
                    }
                    for k_src, p_dst in vid_plat_map.items():
                        v_val = str(vid.get(k_src) or "").strip()
                        if v_val:
                            platforms.setdefault(p_dst, v_val)
                            if p_dst == "huggingface":
                                _add_prov("huggingface", v_val)
                                mcp_tokens.setdefault("huggingface", v_val)
                            elif p_dst in ("fal", "replicate"):
                                mcp_tokens.setdefault(p_dst, v_val)
                    for sk_src, sk_dst in (
                        ("activeProvider", "video_provider"),
                        ("hfVideoModel", "hf_video_model"),
                        ("veoModel", "veo_model"),
                        ("wireflowWorkflowId", "wireflow_workflow_id"),
                        ("kieModel", "kie_video_model"),
                        ("wavespeedModel", "wavespeed_video_model"),
                        ("piapiModel", "piapi_video_model"),
                        ("eachlabsModel", "eachlabs_video_model"),
                        ("minimaxModel", "minimax_video_model"),
                        ("lumaModel", "luma_video_model"),
                        ("customVideoUrl", "custom_video_url"),
                        ("customVideoModel", "custom_video_model"),
                        ("falModel", "fal_video_model"),
                        ("replicateModel", "replicate_video_model"),
                    ):
                        sv = str(vid.get(sk_src) or "").strip()
                        if sv:
                            settings_out.setdefault(sk_dst, sv)
            except Exception:
                pass
        go_file = jc_data / "google_oauth.json"
        if go_file.is_file():
            try:
                gf = json.loads(go_file.read_text(encoding="utf-8"))
                if gf.get("apiKey"):
                    _add_prov("gemini", str(gf["apiKey"]))
                    platforms.setdefault("google_cloud", str(gf["apiKey"]))
                if gf.get("accessToken"):
                    oauth_tokens["google_oauth"] = {
                        "access_token": str(gf["accessToken"]),
                        "refresh_token": str(gf.get("refreshToken") or ""),
                        "client_id": str(gf.get("clientId") or ""),
                        "email": str(gf.get("email") or ""),
                        "name": str(gf.get("name") or ""),
                    }
            except Exception:
                pass
        for fname in ("deploy_tokens.json", "itchio_keys.json", "applovin_keys.json", "levelplay_keys.json"):
            fp = jc_data / fname
            if fp.is_file():
                try:
                    raw = json.loads(fp.read_text(encoding="utf-8"))
                    if fname == "deploy_tokens.json":
                        if raw.get("githubToken"):
                            platforms["github"] = str(raw["githubToken"])
                            mcp_tokens["github"] = str(raw["githubToken"])
                        if raw.get("vercelToken"):
                            platforms["vercel"] = str(raw["vercelToken"])
                            mcp_tokens["vercel"] = str(raw["vercelToken"])
                        if raw.get("googleApiKey"):
                            platforms.setdefault("google_cloud", str(raw["googleApiKey"]))
                    elif fname == "itchio_keys.json" and raw.get("apiKey"):
                        platforms["itchio"] = str(raw["apiKey"])
                    elif fname == "applovin_keys.json":
                        platforms["applovin"] = json.dumps(raw)
                    elif fname == "levelplay_keys.json":
                        platforms["unity_levelplay"] = json.dumps(raw)
                except Exception:
                    pass
        jc_mcp = jc_data / "mcp_connectors.json"
        if jc_mcp.is_file():
            try:
                mj = json.loads(jc_mcp.read_text(encoding="utf-8"))
                for c in (mj.get("connectors") or []):
                    cid = str(c.get("id") or "").strip()
                    if not cid:
                        continue
                    tr = str(c.get("transport") or ("http" if c.get("serverUrl") else "stdio"))
                    cmd_u = str(c.get("serverUrl") or c.get("command") or "")
                    mcp_servers.append({
                        "id": cid,
                        "name": str(c.get("name") or cid),
                        "transport": tr,
                        "command_or_url": cmd_u,
                        "auth_type": str(c.get("authType") or "mcp_oauth"),
                        "oauth_url": cmd_u if tr == "http" else "",
                        "enabled": bool(c.get("enabled", True)),
                    })
                    tok = str(((c.get("oauth") or {}).get("accessToken")) or c.get("bearerToken") or c.get("token") or ((c.get("headers") or {}).get("Authorization") or "")).replace("Bearer ", "").strip()
                    if tok:
                        mcp_tokens[cid] = tok
            except Exception:
                pass

    # 4. ~/.gemini/config/mcp_config.json (AntiGem MCP servers & auth tokens)
    for g_mcp in (home / ".gemini" / "config" / "mcp_config.json", home / ".gemini" / "antigravity" / "mcp_config.json"):
        if g_mcp.is_file():
            try:
                gj = json.loads(g_mcp.read_text(encoding="utf-8"))
                for sid, cfg in (gj.get("mcpServers") or {}).items():
                    if not isinstance(cfg, dict):
                        continue
                    url = str(cfg.get("serverUrl") or cfg.get("url") or cfg.get("httpUrl") or "")
                    cmd = str(cfg.get("command") or "")
                    args_str = " ".join(str(x) for x in (cfg.get("args") or []))
                    cmd_u = url or f"{cmd} {args_str}".strip()
                    tr = "http" if url.startswith("http") else "stdio"
                    if not cmd_u:
                        continue
                    mcp_servers.append({
                        "id": str(sid),
                        "name": str(sid).replace("_", " ").title(),
                        "transport": tr,
                        "command_or_url": cmd_u,
                        "auth_type": "oauth_or_token" if tr == "http" else "none",
                        "oauth_url": cmd_u if tr == "http" else "",
                        "enabled": True,
                    })
                    hdrs = cfg.get("headers") or {}
                    auth_h = str(hdrs.get("Authorization") or hdrs.get("x-api-key") or "").replace("Bearer ", "").strip()
                    if auth_h:
                        mcp_tokens[str(sid)] = auth_h
            except Exception:
                pass

    # 5. Google OAuth Installed client JSON + Firebase/Service Account JSON in Downloads
    g_cli = detect_local_google_client()
    if g_cli.get("client_id"):
        settings_out["google_oauth_client_id"] = g_cli["client_id"]
    if g_cli.get("client_secret"):
        settings_out["google_oauth_client_secret"] = g_cli["client_secret"]
    for d in (Path("/sdcard/Download"), home / "Downloads"):
        if not d.is_dir():
            continue
        for fp in list(d.glob("google-services*.json")) + list(d.glob("jarvis-8381b-*.json")):
            try:
                jd = json.loads(fp.read_text(encoding="utf-8"))
                if jd.get("type") == "service_account" and jd.get("private_key"):
                    platforms["google_search_console"] = json.dumps(jd)
                elif "client" in jd and jd["client"]:
                    api_keys = jd["client"][0].get("api_key") or []
                    if api_keys and api_keys[0].get("current_key"):
                        platforms["firebase"] = str(api_keys[0]["current_key"])
            except Exception:
                pass

    return {
        "ok": True,
        "provider_keys": prov_keys,
        "platforms": platforms,
        "settings": settings_out,
        "oauth_tokens": oauth_tokens,
        "mcp_servers": mcp_servers,
        "mcp_tokens": mcp_tokens,
    }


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
        "mcp_imported": 0,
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
            "Always verify builds before claiming success and keep UI/ad reporting strictly truthful."
        ),
        scope="global",
        mode="always",
    )

    # 5. Optional local token/config/MCP import when triggered locally by user on their device
    report["oauth_imported"] = import_local_cli_oauth(vault)
    if import_local_tokens:
        bundle = collect_local_device_bundle(db=db, vault=vault)
        for pid, keys in (bundle.get("provider_keys") or {}).items():
            if keys:
                merged = list(dict.fromkeys([*vault.get_provider_keys(pid), *keys]))
                vault.set_provider_keys(pid, merged)
                report["platforms_imported"].append(f"{pid}_keys")
        for pl, val in (bundle.get("platforms") or {}).items():
            try:
                parsed = json.loads(val) if val.startswith("{") else {"token": val}
            except Exception:
                parsed = {"token": val}
            vault.set_platform_secret(pl, parsed)
            report["platforms_imported"].append(pl)
        for sk, sv in (bundle.get("settings") or {}).items():
            if sv and not db.get_setting(sk, ""):
                db.set_setting(sk, sv)
        for op, otok in (bundle.get("oauth_tokens") or {}).items():
            if isinstance(otok, dict) and otok.get("access_token"):
                vault.set_oauth_token(op, otok)
                report["oauth_imported"].append(op)
        for ms in (bundle.get("mcp_servers") or []):
            try:
                db.register_mcp_server(
                    ms["id"], ms["name"], ms["transport"], ms["command_or_url"],
                    env={"auth_type": ms.get("auth_type", "mcp_oauth"), "oauth_url": ms.get("oauth_url", "")},
                    enabled=bool(ms.get("enabled", True)),
                )
                report["mcp_imported"] += 1
            except Exception:
                pass
        for msid, mtok in (bundle.get("mcp_tokens") or {}).items():
            if mtok:
                vault.set_platform_secret(f"mcp:{msid}", {"token": mtok})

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
