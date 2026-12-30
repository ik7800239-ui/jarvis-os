"""1:1 Android JarvisBridge parity server & dispatcher for JarvisOS Linux (.deb).

Serves the exact Starry Night `ui/index.html` asset over loopback HTTP with an
injected `/desktop-bridge.js` shim + Server-Sent Events (`/api/desktop/events`),
delegating every single operation directly to `jarvis_os_core` (`JarvisAgent`,
`JarvisDatabase`, `SecretVault`, `PtyManager`, `oauth`, `agy_runner`, `tools`).

Runs on ultra-low RAM (< 40 MB Python backend) suitable for Core 2 Duo / 2 GB RAM.
"""

from __future__ import annotations

import base64
import collections
import http.server
import json
import mimetypes
import os
import queue
import re
import shutil
import signal
import socketserver
import subprocess
import sys
import threading
import time
import urllib.parse
import uuid
import webbrowser
from pathlib import Path
from typing import Any, Callable

from jarvis_os_core import __version__
from jarvis_os_core.agent import JarvisAgent
from jarvis_os_core.antigem_sync import export_antigem_chat, list_antigem_sessions
from jarvis_os_core.brain_sync import export_backup_archive, sync_brain
from jarvis_os_core.cloud_sync import cloud_login_and_sync, cloud_sync_now, get_cloud_status
from jarvis_os_core.config import (
    BUILTIN_AGENTS,
    DATA_DIR,
    get_catalog_stats,
    get_skills_catalog_summary,
    load_skill_plugin_detail,
    search_skills_catalog,
)
from jarvis_os_core.oauth import (
    build_google_pkce_auth_url,
    detect_local_google_client,
    poll_github_device_token,
    prepare_mcp_oauth_pkce,
    start_github_device_flow,
    wait_google_pkce_callback,
    wait_mcp_oauth_callback,
)
from jarvis_os_core.pty_bridge import PtyManager
from jarvis_os_core.tools import call_http_mcp, call_stdio_mcp

SPONSOR_DEFAULT_URLS = (
    "https://uplcm.com/4/12492518",
    "https://uplcm.com/4/12492690",
)


def find_ui_html_path() -> Path:
    """Locate the canonical Starry Night `ui/index.html` in installed .deb or dev tree."""
    here = Path(__file__).resolve()
    candidates = [
        here.parents[1] / "ui" / "index.html",
        Path("/usr/lib/jarvis-os/ui/index.html"),
        here.parents[2] / "android-app" / "assets" / "ui" / "index.html",
    ]
    for p in candidates:
        if p.is_file():
            return p
    raise FileNotFoundError("JarvisOS ui/index.html not found in /usr/lib/jarvis-os/ui or android-app/assets/ui")


def open_url_in_external_browser(url: str) -> bool:
    """Always open sign-in, OAuth, and external links in the OS default browser."""
    clean = (url or "").strip()
    if not clean:
        return False
    for opener in ("xdg-open", "sensible-browser", "x-www-browser"):
        bin_path = shutil.which(opener)
        if bin_path:
            try:
                subprocess.Popen(
                    [bin_path, clean],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    start_new_session=True,
                )
                return True
            except Exception:
                pass
    try:
        return bool(webbrowser.open(clean, new=2))
    except Exception:
        return False


def _find_cli_binary(name: str) -> str:
    hit = shutil.which(name)
    if hit:
        return hit
    local_candidate = Path.home() / ".local" / "bin" / name
    return str(local_candidate) if local_candidate.is_file() else ""


class JarvisDesktopBridge:
    """Implements all 100 JarvisBridge methods with 1:1 Android schema compatibility."""

    def __init__(
        self,
        agent: JarvisAgent | None = None,
        on_toggle_floating_orb: Callable[[], None] | None = None,
        on_pick_file: Callable[[str], str] | None = None,
        on_copy_clipboard: Callable[[str], None] | None = None,
        on_toggle_browser_preview: Callable[[bool, str], None] | None = None,
    ) -> None:
        self.agent = agent or JarvisAgent()
        self.db = self.agent.db
        self.vault = self.agent.vault
        self.pty_mgr = PtyManager()

        self._on_toggle_floating_orb = on_toggle_floating_orb
        self._on_pick_file = on_pick_file
        self._on_copy_clipboard = on_copy_clipboard
        self._on_toggle_browser_preview = on_toggle_browser_preview

        self._sse_clients: list[queue.Queue[str]] = []
        self._sse_lock = threading.Lock()
        self._browser_logs: collections.deque[dict[str, Any]] = collections.deque(maxlen=150)
        self._pty_threads: dict[str, bool] = {}
        self._social_stop = threading.Event()
        threading.Thread(target=self._social_scheduler_loop, daemon=True).start()

        self._dispatch: dict[str, Callable[..., Any]] = {
            "bootstrap": self.bootstrap,
            "listThreads": self.list_threads,
            "createThread": self.create_thread,
            "getMessages": self.get_messages,
            "forkThread": self.fork_thread,
            "switchThreadModel": self.switch_thread_model,
            "clearProviderQuarantine": self.clear_provider_quarantine,
            "switchAgent": self.switch_agent,
            "saveAgentToken": self.save_agent_token,
            "sendPromptAsync": self.send_prompt_async,
            "sendPromptWithAttachmentsAsync": self.send_prompt_with_attachments_async,
            "stopGeneration": self.stop_generation,
            "regenerateTurnAsync": self.regenerate_turn_async,
            "enqueueMessage": self.enqueue_message,
            "listQueue": self.list_queue,
            "popNextQueued": self.pop_next_queued,
            "promoteQueued": self.promote_queued,
            "removeQueued": self.remove_queued,
            "clearQueue": self.clear_queue,
            "launchCameraCapture": self.launch_camera_capture,
            "launchPhotoPicker": lambda: self._launch_file_picker("image"),
            "launchVideoPicker": lambda: self._launch_file_picker("video"),
            "launchDocumentPicker": lambda: self._launch_file_picker("file"),
            "openInExternalBrowser": self.open_in_external_browser,
            "getBrowserConsoleLogs": self.get_browser_console_logs,
            "showEmbeddedBrowser": self.show_embedded_browser,
            "browserExec": self.browser_exec,
            "cookies_dump": self.browser_cookies_dump_fallback if hasattr(self, "browser_cookies_dump_fallback") else (lambda: "{}"),
            "saveBrowserSessionCookies": self.save_browser_session_cookies,
            "listBrowserSavedSites": self.list_browser_saved_sites,
            "clearBrowserSiteCookies": self.clear_browser_site_cookies,
            "installBrowserExtensionAsync": self.install_browser_extension_async,
            "listBrowserExtensionsJson": self.list_browser_extensions_json,
            "toggleBrowserExtension": self.toggle_browser_extension,
            "installGitToolAsync": self.install_git_tool_async,
            "saveProviderKeys": self.save_provider_keys,
            "removeProviderKey": self.remove_provider_key,
            "searchCatalog": self.search_catalog,
            "searchMcpCatalog": self.search_mcp_catalog,
            "getProviderModels": self.get_provider_models,
            "addCustomProvider": self.add_custom_provider,
            "deleteProvider": self.delete_provider,
            "testProviderAsync": self.test_provider_async,
            "loadModelsAsync": self.load_models_async,
            "probeAndPruneAllAsync": self.probe_and_prune_all_async,
            "verifyProviderKeysAsync": self.verify_provider_keys_async,
            "verifyAllProviderKeysAsync": self.verify_all_provider_keys_async,
            "runBrowserAction": self.run_browser_action,
            "saveSetting": self.save_setting,
            "savePlatformToken": self.save_platform_token,
            "toggleMcpServer": self.toggle_mcp_server,
            "saveMcpToken": self.save_mcp_token,
            "addCustomMcp": self.add_custom_mcp,
            "disconnectMcp": self.disconnect_mcp,
            "cloneMcpAccount": self.clone_mcp_account,
            "probeMcpAsync": self.probe_mcp_async,
            "connectMcpAuthAsync": self.connect_mcp_auth_async,
            "searchLiveMcpRegistryAsync": self.search_live_mcp_registry_async,
            "syncAntigemMcpAsync": self.sync_antigem_mcp_async,
            "syncLocalDeviceVaultAsync": self.sync_local_device_vault_async,
            "saveNote": self.save_note,
            "saveMemory": self.save_memory,
            "deleteMemory": self.delete_memory,
            "searchMemories": self.search_memories,
            "backupMemoriesToSdcard": self.backup_memories_to_sdcard,
            "restoreMemoriesFromSdcard": self.restore_memories_from_sdcard,
            "restoreCheckpoint": self.restore_checkpoint,
            "listSavedAccounts": self.list_saved_accounts,
            "upsertSavedAccount": self.upsert_saved_account,
            "switchSavedAccount": self.switch_saved_account,
            "signOutSavedAccount": self.sign_out_saved_account,
            "deleteSavedAccount": self.delete_saved_account,
            "saveSkill": self.save_skill,
            "deleteSkill": self.delete_skill,
            "searchSkillsCatalog": self.search_skills_catalog_json,
            "activateCatalogSkill": self.activate_catalog_skill_json,
            "cloudEmailLoginAsync": self.cloud_email_login_async,
            "cloudSyncNowAsync": self.cloud_sync_now_async,
            "getCloudAuthStatusJson": self.get_cloud_auth_status_json,
            "saveSlashCommand": self.save_slash_command,
            "deleteSlashCommand": self.delete_slash_command,
            "requestAllFilesAccess": self.request_all_files_access,
            "getPermissionStatus": self.get_permission_status,
            "startGooglePkceExternalAuth": self.start_google_pkce_external_auth,
            "startJarvisAiGoogleSignIn": self.start_jarvis_ai_google_sign_in,
            "syncGoogleFromCompanion": self.sync_google_from_companion,
            "openOAuthUrl": lambda url="": self.open_external_auth_url(url, "google_oauth"),
            "openExternalAuthUrl": self.open_external_auth_url,
            "startGithubDeviceAuthAsync": self.start_github_device_auth_async,
            "runCliViaBridgeAsync": self.run_cli_via_bridge_async,
            "startPtySessionAsync": self.start_pty_session_async,
            "sendPtyInput": self.send_pty_input,
            "sendPtySignal": self.send_pty_signal,
            "resizePty": self.resize_pty,
            "closePtySession": self.close_pty_session,
            "connectTermuxAsync": self.connect_termux_async,
            "wakeTermuxServeIntent": self.wake_termux_serve_intent,
            "wakeAndSyncBridgeAsync": self.wake_and_sync_bridge_async,
            "syncFromTermuxDaemonAsync": self.sync_from_termux_daemon_async,
            "startAntigravityEngineAsync": self.start_antigravity_engine_async,
            "importAntigemChatsAsync": self.import_antigem_chats_async,
            "getAntigemSessionsJson": self.get_antigem_sessions_json,
            "checkAgyUpdateAsync": self.check_agy_update_async,
            "getAgyStatusAsync": self.get_agy_status_async,
            "startAgyLoginAsync": self.start_agy_login_async,
            "getAgyLoginStatusAsync": self.get_agy_login_status_async,
            "submitAgyCodeAsync": self.submit_agy_code_async,
            "switchAgyAccountAsync": self.switch_agy_account_async,
            "snapshotAgyAccountAsync": self.snapshot_agy_account_async,
            "deleteAgyAccountAsync": self.delete_agy_account_async,
            "getHotGateStatus": self.get_hot_gate_status,
            "hotGateAction": self.hot_gate_action,
            "installAgyNativeAsync": self.install_agy_native_async,
            "launchHybridSetupAsync": self.launch_hybrid_setup_async,
            "openMiniApp": self.open_mini_app,
            "openYoutubeStudioBrowser": self.open_youtube_studio_browser,
            "speakText": self.speak_text,
            "stopSpeaking": self.stop_speaking,
            "setVoiceConfig": self.set_voice_config,
            "getOfflineVoiceStatus": self.get_offline_voice_status,
            "downloadOfflineVoicePack": self.download_offline_voice_pack,
            "shareChatExport": self.share_chat_export,
            "copyText": self.copy_text,
            "startVoiceListen": self.start_voice_listen,
            "toggleFloatingOverlay": self.toggle_floating_overlay,
            "openAccessibilitySettings": self.open_accessibility_settings,
            "runTerminalCmd": self.run_terminal_cmd,
            "runTerminalAsync": self.run_terminal_async,
            "probeTerminalCapsAsync": self.probe_terminal_caps_async,
            "manageTerminalTask": self.manage_terminal_task,
            "listFiles": self.list_files,
            "readFileText": self.read_file_text,
            "saveFileText": self.save_file_text,
            "openTerminalAppPkg": self.open_terminal_app_pkg,
            "getAdsStatusJson": self.get_ads_status_json,
            "watchRewardedAd": self.watch_rewarded_ad,
            "showInterstitialAd": self.show_interstitial_ad,
            "triggerNaturalAdBreak": self.trigger_natural_ad_break,
            "triggerAdPlacement": self.trigger_ad_placement,
            "openSponsorAd": self.open_sponsor_ad,
            "launchAdInspector": self.launch_ad_inspector,
            "toggleAdsTestSuite": self.toggle_ads_test_suite,
            "reloadAds": self.reload_ads,
            "saveSponsorAdUrl": self.save_sponsor_ad_url,
            "copyAdsGaid": self.copy_ads_gaid,
            "isCompanionJarvisInstalled": self.is_companion_jarvis_installed,
            "openJarvisAiApp": self.open_jarvis_ai_app,
            "getRuntimeStateJson": self.get_runtime_state_json,
            "isBatteryOptimizationIgnored": self.is_battery_optimization_ignored,
            "requestIgnoreBatteryOptimization": self.request_ignore_battery_optimization,
            "getFileContentUri": self.get_file_content_uri,
            "openMediaOrFile": self.open_media_or_file,
            "shareMediaOrFile": self.share_media_or_file,
            "exportArtifactToDownloads": self.export_artifact_to_downloads,
            "removeVideoWatermarkAsync": self.remove_video_watermark_async,
            "getSocialStateJson": self.get_social_state_json,
            "installInstaRepoAsync": self.install_insta_repo_async,
            "saveInstagramAuthAsync": self.save_instagram_auth_async,
            "generateVideoForChatAsync": self.generate_video_for_chat_async,
            "generateSocialBatchAsync": self.generate_social_batch_async,
            "triggerSocialUploadNowAsync": self.trigger_social_upload_now_async,
            "runDueSocialPostsAsync": self.run_due_social_posts_async,
            "deleteSocialPost": self.delete_social_post,
            "clearSocialQueue": self.clear_social_queue,
            "saveSocialScheduleSettings": self.save_social_schedule_settings,
            "editSocialPost": self.edit_social_post,
            "bulkUpdateSocialPosts": self.bulk_update_social_posts,
            "spreadSocialDraftsDaily": self.spread_social_drafts_daily,
            "regenerateSocialVideoAsync": self.regenerate_social_video_async,
            "openProviderBrowserSignIn": self.open_provider_browser_sign_in,
            "syncBrowserProviderCookies": self.sync_browser_provider_cookies,
            "runSwarmTaskAsync": self.run_swarm_task_async,
            "talkSwarmAgentAsync": self.talk_swarm_agent_async,
        }

    # --- Event Streaming (SSE -> window.on*) ---
    def register_sse_client(self) -> queue.Queue[str]:
        q: queue.Queue[str] = queue.Queue(maxsize=256)
        with self._sse_lock:
            self._sse_clients.append(q)
        return q

    def unregister_sse_client(self, q: queue.Queue[str]) -> None:
        with self._sse_lock:
            if q in self._sse_clients:
                self._sse_clients.remove(q)

    def emit_callback(self, fn_name: str, *args: Any) -> None:
        payload = json.dumps({"fn": fn_name, "args": list(args)}, ensure_ascii=False)
        msg = f"event: bridge_callback\ndata: {payload}\n\n"
        with self._sse_lock:
            dead: list[queue.Queue[str]] = []
            for q in self._sse_clients:
                try:
                    q.put_nowait(msg)
                except queue.Full:
                    dead.append(q)
            for q in dead:
                self._sse_clients.remove(q)

    def _run_bg(self, fn: Callable[[], None]) -> None:
        threading.Thread(target=fn, daemon=True).start()

    def dispatch(self, method: str, args: list[Any] | None = None) -> Any:
        handler = self._dispatch.get(method)
        if not handler:
            raise KeyError(f"Unknown JarvisBridge method: {method}")
        return handler(*(args or []))

    def has_method(self, method: str) -> bool:
        return method in self._dispatch

    # --- Helper Enrichment Matching JarvisDbHelper.java ---
    def _enrich_provider(self, p: dict[str, Any]) -> dict[str, Any]:
        pid = p["id"]
        keys = self.vault.get_provider_keys(pid)
        oauth = self.vault.get_oauth_token(pid)
        oauth_ok = bool(oauth and (oauth.get("access_token") or oauth.get("refresh_token")))
        is_local = p.get("auth_type") == "local"
        last_st = str(p.get("last_status") or "")
        connected = bool(keys or oauth_ok or (is_local and "connected" in last_st.lower()))
        mods = p.get("models") or p.get("fallback_models") or []
        masked = [f"{k[:6]}...{k[-4:]}" if len(k) > 10 else "****" for k in keys]
        return {
            **p,
            "keys_count": len(keys),
            "keys_masked": masked,
            "oauth_connected": oauth_ok,
            "connected": connected,
            "models_count": len(mods),
        }

    def _bootstrap_providers_summary(self) -> list[dict[str, Any]]:
        all_p = self.db.list_providers()
        slim: list[dict[str, Any]] = []
        for idx, raw_p in enumerate(all_p):
            p = self._enrich_provider(raw_p)
            if not (p["connected"] or p.get("is_custom") or idx < 40):
                continue
            mods = p.get("models") or []
            p["models"] = mods[:12]
            slim.append(p)
        return slim

    def _enriched_agents(self) -> list[dict[str, Any]]:
        has_any_key = any(
            self.vault.get_provider_keys(k)
            for k in ("gemini", "groq", "openrouter", "openai", "anthropic")
        ) or bool(self.vault.get_oauth_token("google_oauth"))
        agy_ok = self.agent.agy.is_signed_in()
        out = []
        for spec in BUILTIN_AGENTS:
            aid = spec["id"]
            hint = spec.get("provider_hint", "")
            tok = self.vault.get_oauth_token(aid) or self.vault.get_oauth_token(hint)
            connected = (
                agy_ok
                if aid == "antigravity"
                else bool(tok or self.vault.get_provider_keys(hint) or has_any_key)
            )
            out.append({**spec, "subtitle": spec.get("tagline", ""), "connected": connected})
        return out

    def _enriched_mcp_servers(self) -> list[dict[str, Any]]:
        vdata = self.vault._load_data()
        platforms = vdata.get("platforms") or {}
        oauths = vdata.get("oauth") or {}
        gh_tok = str((platforms.get("github") or {}).get("token") or (oauths.get("github_oauth") or {}).get("access_token") or "")
        google_tok = str((oauths.get("google_oauth") or {}).get("access_token") or "")
        hf_tok = str(
            (platforms.get("mcp:huggingface") or {}).get("token")
            or (oauths.get("huggingface") or {}).get("access_token")
            or (platforms.get("huggingface") or {}).get("token")
            or ""
        )
        settings = self.db.get_all_settings()
        out = []
        for m in self.db.list_mcp_servers():
            meta: dict[str, Any] = {}
            try:
                meta = json.loads(m.get("env_json") or "{}")
            except Exception:
                meta = {}
            sid = m["id"]
            cu = str(m.get("command_or_url") or "")
            auth_type = meta.get("auth_type", "none")
            transport = m.get("transport", "http")
            ov = oauths.get(sid) or {}
            tok = str((platforms.get(f"mcp:{sid}") or {}).get("token") or ov.get("access_token") or "")
            if not tok and sid == "github":
                tok = gh_tok
            if not tok and (sid.startswith("google_") or sid == "stitch"):
                tok = google_tok
            if not tok and (sid == "hfspace_video" or sid.startswith("hf_") or sid == "huggingface" or "mcp-hfspace" in cu or cu.startswith("hfmodel://")):
                tok = hf_tok
            has_tok = bool(tok)
            raw_probed = bool(settings.get(f"mcp_probed:{sid}", ""))
            probed_live = (transport == "builtin") or (raw_probed and (auth_type == "none" or has_tok))
            out.append({
                **m,
                "enabled": bool(m.get("enabled", 1)),
                "auth_type": auth_type,
                "oauth_url": meta.get("oauth_url", ""),
                "pricing_tier": meta.get("pricing_tier", "free" if auth_type == "none" else "freemium"),
                "has_token": has_tok,
                "probed_ready": probed_live,
                "signed_in": (transport == "builtin") or has_tok or (transport == "http" and auth_type == "none" and probed_live),
            })
        return out

    def _platform_vault_summary(self) -> dict[str, Any]:
        plats = ("github", "vercel", "monetag", "unity_levelplay", "applovin", "itchio", "google_search_console")
        out: dict[str, Any] = {}
        count = 0
        for p in plats:
            vals = self.vault.get_platform_secret(p)
            has = bool(vals and any(str(v).strip() for v in vals.values()))
            out[p] = has
            if has:
                count += 1
        out["_saved_count"] = count
        return out

    def _permissions_dict(self) -> dict[str, Any]:
        return {
            "all_files_granted": True,
            "overlay_granted": True,
            "accessibility_enabled": True,
            "mic_granted": bool(shutil.which("arecord") or shutil.which("parecord")),
            "camera_granted": bool(shutil.which("fswebcam") or shutil.which("ffmpeg")),
            "desktop_platform": "linux",
        }

    # --- 1. Bootstrap & Threads ---
    def bootstrap(self) -> str:
        settings = self.db.get_all_settings()
        settings.setdefault("desktop_platform", "linux")
        settings["jarvis_os_version"] = __version__
        perms = self._permissions_dict()
        all_mcps = self._enriched_mcp_servers()
        slim_mcps = [
            m for idx, m in enumerate(all_mcps)
            if m.get("transport") == "builtin" or m.get("enabled") or m.get("has_token") or m.get("signed_in") or idx < 220
        ]
        payload = {
            "ok": True,
            "settings": settings,
            "providers": self._bootstrap_providers_summary(),
            "catalog_stats": get_catalog_stats(),
            "agents": self._enriched_agents(),
            "mcp_servers": slim_mcps,
            "mcp_total_count": len(all_mcps),
            "saved_accounts": self.db.list_saved_accounts(),
            "skills": self.db.list_skills(),
            "skills_catalog_stats": get_skills_catalog_summary().get("stats", {}),
            "featured_skill_repos": get_skills_catalog_summary().get("repos", []),
            "cloud_auth": get_cloud_status(self.db, self.vault),
            "slash_commands": self.db.list_slash_commands(),
            "recent_checkpoints": self.db.list_recent_checkpoints(25),
            "platforms_summary": self._platform_vault_summary(),
            "threads": self.db.list_threads(""),
            "memories": self.db.list_memories(""),
            "notes": self.db.list_notes(),
            "all_files_granted": True,
            "accessibility_enabled": True,
            "overlay_granted": True,
            "permissions": perms,
        }
        return json.dumps(payload, ensure_ascii=False)

    def list_threads(self, query: str = "") -> str:
        return json.dumps(self.db.list_threads(query=str(query or "")), ensure_ascii=False)

    def create_thread(self, title: str = "New Chat", project: str = "jarvis-os") -> str:
        th = self.db.create_thread(
            title=str(title or "New Chat"),
            project_name=str(project or "jarvis-os"),
            backend_source="jarvis_os",
        )
        return json.dumps(th, ensure_ascii=False)

    def get_messages(self, thread_id: str = "") -> str:
        return json.dumps(self.db.get_messages(str(thread_id or "")), ensure_ascii=False)

    def fork_thread(self, src_thread_id: str = "") -> str:
        return json.dumps(self.db.fork_thread(str(src_thread_id or ""), " (Fork)"), ensure_ascii=False)

    def switch_thread_model(self, thread_id: str = "", provider_id: str = "", model_id: str = "") -> None:
        if thread_id and provider_id:
            self.clear_provider_quarantine(provider_id)
            self.db.switch_thread_model(str(thread_id), str(provider_id), str(model_id or "auto"))

    def clear_provider_quarantine(self, provider_id: str = "") -> None:
        pid = str(provider_id or "").strip()
        if not pid:
            return
        try:
            from jarvis_os_core.providers import FailoverRouter, ProviderClient
            FailoverRouter(self.db, self.vault, ProviderClient(self.db, self.vault)).clear_provider_quarantine(pid)
        except Exception:
            pass

    def switch_agent(self, agent_id: str = "") -> None:
        clean = str(agent_id or "").strip()
        if clean:
            self.db.set_setting("active_agent", clean)

    def save_agent_token(self, agent_id: str = "", token: str = "") -> None:
        clean = str(agent_id or "").strip()
        tok = str(token or "").strip()
        if clean:
            self.vault.set_oauth_token(clean, {"access_token": tok} if tok else {})

    # --- 2. Chat Turns, Streaming & Stop ---
    def send_prompt_async(self, thread_id: str = "", prompt: str = "", provider_id: str = "", model_id: str = "") -> None:
        self.send_prompt_with_attachments_async(thread_id, prompt, provider_id, model_id, "[]")

    def send_prompt_with_attachments_async(
        self,
        thread_id: str = "",
        prompt: str = "",
        provider_id: str = "",
        model_id: str = "",
        attachments_json: str = "[]",
    ) -> None:
        def _worker() -> None:
            try:
                tid = str(thread_id or "").strip()
                if not tid:
                    tid = self.db.create_thread("New Chat", "jarvis-os")["id"]
                text = str(prompt or "").strip()
                try:
                    atts = json.loads(attachments_json or "[]")
                except Exception:
                    atts = []
                att_lines: list[str] = []
                if isinstance(atts, list):
                    for a in atts[:8]:
                        if isinstance(a, dict):
                            kind = a.get("kind", "file")
                            name = a.get("name", "attachment")
                            path = a.get("path", "")
                            size = a.get("size", 0)
                            desc = f"[Attached {kind}: {name}"
                            if path:
                                desc += f" | path={path}"
                            if size:
                                desc += f" | size={size}B"
                            desc += "]"
                            att_lines.append(desc)
                full_prompt = ("\n".join(att_lines) + "\n\n" + text).strip() if att_lines else text
                prov = None if provider_id in ("", "auto") else str(provider_id)
                mod = None if model_id in ("", "auto") else str(model_id)
                msg = self.agent.run_turn(
                    thread_id=tid,
                    user_text=full_prompt or "[Attachment sent]",
                    provider_override=prov,
                    model_override=mod,
                    on_event=lambda ev: self.emit_callback("onAgentLiveEvent", ev),
                )
                self.emit_callback("onAgentTurnDone", msg)
            except Exception as exc:
                self.emit_callback("onAgentTurnError", {"error": str(exc)})

        self._run_bg(_worker)

    def stop_generation(self) -> None:
        self.agent.request_stop()

    def regenerate_turn_async(self, thread_id: str = "", provider_id: str = "", model_id: str = "") -> None:
        msgs = self.db.get_messages(str(thread_id or ""))
        last_user = next((m.get("content", "") for m in reversed(msgs) if m.get("role") == "user"), "")
        if last_user:
            self.send_prompt_async(thread_id, last_user, provider_id, model_id)

    # --- 3. Queue ---
    def enqueue_message(self, thread_id: str = "", prompt: str = "", attachments_json: str = "[]") -> str:
        try:
            atts = json.loads(attachments_json or "[]")
        except Exception:
            atts = []
        return json.dumps(self.db.enqueue_message(str(thread_id), str(prompt), atts if isinstance(atts, list) else []), ensure_ascii=False)

    def list_queue(self, thread_id: str = "") -> str:
        return json.dumps(self.db.list_queue(str(thread_id)), ensure_ascii=False)

    def pop_next_queued(self, thread_id: str = "") -> str:
        res = self.db.pop_next_queued(str(thread_id))
        return json.dumps(res or {}, ensure_ascii=False)

    def promote_queued(self, thread_id: str = "", item_id: str = "") -> str:
        return json.dumps(self.db.promote_queued(str(thread_id), str(item_id)), ensure_ascii=False)

    def remove_queued(self, thread_id: str = "", item_id: str = "") -> str:
        self.db.remove_queued(str(item_id))
        return json.dumps(self.db.list_queue(str(thread_id)), ensure_ascii=False)

    def clear_queue(self, thread_id: str = "") -> str:
        self.db.clear_queue(str(thread_id))
        return "[]"

    # --- 4. Attachments, Camera, Clipboard & Speech ---
    def _pick_local_file_dialog(self, kind: str) -> str:
        if self._on_pick_file:
            try:
                p = self._on_pick_file(kind)
                if p:
                    return p
            except Exception:
                pass
        if shutil.which("zenity"):
            try:
                cmd = ["zenity", "--file-selection", f"--title=Attach {kind.title()}"]
                if kind == "image":
                    cmd.append("--file-filter=Images | *.png *.jpg *.jpeg *.webp *.gif")
                elif kind == "video":
                    cmd.append("--file-filter=Videos | *.mp4 *.webm *.mkv *.mov")
                out = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
                if out.returncode == 0 and out.stdout.strip():
                    return out.stdout.strip()
            except Exception:
                pass
        if shutil.which("kdialog"):
            try:
                out = subprocess.run(["kdialog", "--getopenfilename", str(Path.home())], capture_output=True, text=True, timeout=60)
                if out.returncode == 0 and out.stdout.strip():
                    return out.stdout.strip()
            except Exception:
                pass
        return ""

    def _emit_file_attachment(self, file_path: str, kind_hint: str) -> None:
        p = Path(file_path)
        if not p.is_file():
            return
        mime, _ = mimetypes.guess_type(str(p))
        kind = kind_hint
        if mime and mime.startswith("image/"):
            kind = "image"
        elif mime and mime.startswith("video/"):
            kind = "video"
        b64 = ""
        size = p.stat().st_size
        if kind == "image" and size <= 512 * 1024:
            try:
                b64 = base64.b64encode(p.read_bytes()).decode("ascii")
            except Exception:
                b64 = ""
        self.emit_callback("onChatAttachmentAdded", {
            "ok": True,
            "kind": kind,
            "name": p.name,
            "path": str(p),
            "size": size,
            "base64": b64,
        })

    def _launch_file_picker(self, kind: str) -> None:
        def _worker() -> None:
            path = self._pick_local_file_dialog(kind)
            if path:
                self._emit_file_attachment(path, kind)
        self._run_bg(_worker)

    def launch_camera_capture(self) -> None:
        def _worker() -> None:
            cap_dir = DATA_DIR / "captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            out_img = cap_dir / f"cam_{int(time.time())}.jpg"
            if shutil.which("fswebcam") and Path("/dev/video0").exists():
                r = subprocess.run(["fswebcam", "-r", "640x480", "--no-banner", str(out_img)], capture_output=True, timeout=10)
                if r.returncode == 0 and out_img.is_file():
                    self._emit_file_attachment(str(out_img), "image")
                    return
            # Clean fallback to photo file picker if webcam isn't attached
            path = self._pick_local_file_dialog("image")
            if path:
                self._emit_file_attachment(path, "image")
            else:
                self.emit_callback("_desktopToast", "No webcam detected — select an image or drag-and-drop into chat.")
        self._run_bg(_worker)

    def upload_dropped_attachment(self, name: str, kind: str, size: int, b64: str) -> dict[str, Any]:
        att_dir = DATA_DIR / "attachments"
        att_dir.mkdir(parents=True, exist_ok=True)
        safe_name = Path(name or f"drop_{int(time.time())}").name
        dest = att_dir / f"{uuid.uuid4().hex[:6]}_{safe_name}"
        if b64:
            try:
                dest.write_bytes(base64.b64decode(b64))
                size = dest.stat().st_size
            except Exception:
                pass
        att = {
            "ok": True,
            "kind": kind or "file",
            "name": safe_name,
            "path": str(dest if dest.exists() else safe_name),
            "size": int(size or 0),
            "base64": b64 if (kind == "image" and len(b64 or "") <= 700_000) else "",
        }
        self.emit_callback("onChatAttachmentAdded", att)
        return att

    # --- 5. Providers & Catalog ---
    def search_catalog(self, query: str = "", limit: int = 120) -> str:
        raw = self.db.search_catalog(query=str(query or ""), limit=max(10, min(400, int(limit or 120))))
        enriched_provs = [self._enrich_provider(p) for p in raw.get("providers", [])]
        enriched_provs.sort(key=lambda x: (0 if x.get("connected") else 1, x.get("priority", 50)))
        conn_map = {p["id"]: p.get("connected", False) for p in enriched_provs}
        enriched_mods = []
        for m in raw.get("models", []):
            pid = m.get("provider_id", "")
            conn = conn_map.get(pid)
            if conn is None:
                conn = bool(self.vault.get_provider_keys(pid) or self.vault.get_oauth_token(pid))
            enriched_mods.append({**m, "connected": conn})
        return json.dumps({
            **raw,
            "providers": enriched_provs,
            "models": enriched_mods,
        }, ensure_ascii=False)

    def get_provider_models(self, provider_id: str = "") -> str:
        prov = self.db.get_provider(str(provider_id or ""))
        if not prov:
            return json.dumps({"ok": False, "provider": None, "models": []})
        enr = self._enrich_provider(prov)
        return json.dumps({
            "ok": True,
            "provider": enr,
            "models": enr.get("models") or enr.get("fallback_models") or [],
        }, ensure_ascii=False)

    def save_provider_keys(self, provider_id: str = "", raw_keys: str = "") -> None:
        pid = str(provider_id or "").strip()
    def save_provider_keys(self, provider_id: str = "", raw_keys: str = "") -> None:
        pid = str(provider_id or "").strip()
        if not pid:
            return
        self.db.set_provider_deleted(pid, False)
        self.vault.add_provider_key(pid, str(raw_keys or ""))

    def remove_provider_key(self, provider_id: str = "", index: int = 0) -> str:
        pid = str(provider_id or "").strip()
        if not pid:
            return "[]"
        return json.dumps(self.vault.remove_provider_key(pid, int(index)), ensure_ascii=False)

    def search_mcp_catalog(self, query: str = "", filter_mode: str = "all", limit: int = 60, offset: int = 0) -> str:
        q = str(query or "").strip().lower()
        fm = str(filter_mode or "all").strip()
        all_m = self._enriched_mcp_servers()
        out = []
        for m in all_m:
            hay = f"{m.get('name','')} {m.get('id','')} {m.get('description','')} {m.get('category','')} {m.get('command_or_url','')}".lower()
            if q and q not in hay:
                continue
            auth_t = str(m.get("auth_type") or "none")
            tier = str(m.get("pricing_tier") or ("free" if auth_t == "none" else "paid"))
            tr = str(m.get("transport") or "http")
            sid = str(m.get("id") or "")
            cu = str(m.get("command_or_url") or "")
            if fm == "daily_free" and tier != "daily_free": continue
            if fm == "colab_kaggle" and not any(k in hay for k in ("kaggle", "colab", "jupyter", "notebook")) and sid not in ("kaggle", "colab") and tr != "companion_mcp": continue
            if fm == "openapi" and not sid.startswith("openapi_") and not cu.startswith("openapi://"): continue
            if fm == "hf" and not sid.startswith("hf_") and "mcp-hfspace" not in cu and not cu.startswith("hfmodel://"): continue
            if fm == "free" and tier != "free": continue
            if fm == "paid" and not (tier in ("paid", "freemium") or auth_t != "none"): continue
            if fm == "video" and not any(k in hay for k in ("video", "image", "fal", "runway", "higgsfield", "pixverse", "openvideogen", "heygen", "invideo", "varg", "ghostviral", "pictory", "pollinations", "remotion", "hfspace", "zerogpu", "apipod", "replicate", "luma", "kling", "veo", "minimax", "eachlabs", "51studio", "clipflare", "elevenlabs", "audio", "canva", "figma", "design")): continue
            if fm == "social" and not any(k in hay for k in ("social", "insta", "instagram", "facebook", "meta", "youtube", "tiktok", "twitter", "reddit", "linkedin", "14all", "adweave", "telegram", "whatsapp", "discord", "slack")): continue
            if fm == "dev" and not (m.get("category") in ("dev", "data") or any(k in hay for k in ("github", "vercel", "cloudflare", "supabase", "neon", "prisma", "postgres", "docker", "sentry", "playwright", "linear", "atlassian", "gitmcp", "context7"))): continue
            if fm == "oauth" and auth_t == "none": continue
            if fm == "open" and not (tr == "http" and auth_t == "none"): continue
            if fm == "stdio" and tr != "stdio": continue
            if fm == "connected" and not m.get("signed_in"): continue
            if fm == "builtin" and tr != "builtin": continue
            out.append(m)
        off = max(0, int(offset or 0))
        lim = max(1, min(120, int(limit or 60)))
        return json.dumps({"ok": True, "total": len(out), "total_all": len(all_m), "items": out[off:off+lim]}, ensure_ascii=False)

    def add_custom_provider(
        self,
        name: str = "",
        base_url: str = "",
        proto: str = "openai",
        def_model: str = "gpt-4o-mini",
        api_key: str = "",
    ) -> str:
        p = self.db.add_custom_provider(
            name=str(name or "Custom Provider"),
            base_url=str(base_url or ""),
            protocol=str(proto or "openai"),
            default_model=str(def_model or "gpt-4o-mini"),
        )
        if str(api_key or "").strip():
            self.vault.add_provider_key(p["id"], str(api_key).strip())
        return json.dumps(self._enrich_provider(p), ensure_ascii=False)

    def delete_provider(self, provider_id: str = "") -> str:
        pid = str(provider_id or "").strip()
        if not pid:
            return json.dumps({"ok": False, "error": "Empty provider_id"})
        self.vault.set_provider_keys(pid, [])
        res = self.db.delete_provider(pid)
        return json.dumps(res, ensure_ascii=False)

    def test_provider_async(self, provider_id: str = "") -> None:
        def _worker() -> None:
            res = self.agent.client.test_connection(str(provider_id))
            self.emit_callback("onProviderTested", str(provider_id), res)
        self._run_bg(_worker)

    def load_models_async(self, provider_id: str = "") -> None:
        def _worker() -> None:
            res = self.agent.client.fetch_models(str(provider_id))
            out = {
                "provider_id": str(provider_id),
                "ok": res.get("ok", False),
                "latency_ms": res.get("latency_ms", 0),
                "models_count": len(res.get("models") or []),
                "message": "Models synced cleanly" if res.get("ok") else res.get("message", "Failed"),
            }
            self.emit_callback("onModelsLoaded", str(provider_id), out)
        self._run_bg(_worker)

    def probe_and_prune_all_async(self) -> None:
        def _worker() -> None:
            res = self.agent.router.probe_and_prune_all()
            self.emit_callback("onAllProbed", res)
        self._run_bg(_worker)

    def verify_provider_keys_async(self, provider_id: str = "") -> None:
        def _worker() -> None:
            res = self.agent.client.verify_provider_keys(str(provider_id), prune_dead=True)
            self.emit_callback("onProviderKeysVerified", str(provider_id), res)
        self._run_bg(_worker)

    def verify_all_provider_keys_async(self) -> None:
        def _worker() -> None:
            res = self.agent.router.verify_all_keys(prune_dead=True)
            self.emit_callback("onAllKeysVerified", res)
        self._run_bg(_worker)

    # --- 6. Settings, Vault, MCP, Skills, Slash, Memory, Notes, Checkpoints ---
    def save_setting(self, key: str = "", value: str = "") -> None:
        if key:
            self.db.set_setting(str(key), str(value if value is not None else ""))

    def save_platform_token(self, platform: str = "", token: str = "") -> None:
        if platform:
            self.vault.set_platform_secret(str(platform).strip(), {"token": str(token or "").strip()})

    def toggle_mcp_server(self, sid: str = "", enabled: bool = True) -> None:
        self.db.toggle_mcp_server(str(sid), bool(enabled))

    def save_mcp_token(self, sid: str = "", token: str = "") -> None:
        if sid:
            val = str(token or "").strip()
            if val:
                self.vault.set_platform_secret(f"mcp:{sid}", {"token": val})
            else:
                self.vault.clear_platform_secret(f"mcp:{sid}", "token")
                self.db.set_setting(f"mcp_probed:{sid}", "")

    def add_custom_mcp(self, name: str = "", url: str = "", auth_url: str = "", token: str = "") -> str:
        slug = re.sub(r"[^a-z0-9]+", "_", str(name or "custom").lower()).strip("_")[:20] or "custom"
        sid = self.db.register_mcp_server(
            f"mcp_{slug}",
            str(name or "Custom MCP"),
            "http" if str(url or "").strip().startswith(("http://", "https://")) else "stdio",
            str(url or ""),
            env={"auth_type": "oauth_or_token" if (auth_url or token) else "none", "oauth_url": str(auth_url or "")},
            enabled=True,
            allow_unique=True,
        )
        if str(token or "").strip():
            self.vault.set_platform_secret(f"mcp:{sid}", {"token": str(token).strip()})
        return json.dumps(self._enriched_mcp_servers(), ensure_ascii=False)

    def disconnect_mcp(self, sid: str = "") -> str:
        self.db.disconnect_mcp_server(str(sid or ""), vault=self.vault)
        return json.dumps(self._enriched_mcp_servers(), ensure_ascii=False)

    def clone_mcp_account(self, sid: str = "", label: str = "") -> str:
        self.db.clone_mcp_server(str(sid or ""), str(label or ""))
        return json.dumps(self._enriched_mcp_servers(), ensure_ascii=False)

    def probe_mcp_async(self, sid: str = "") -> None:
        def _worker() -> None:
            mcps = {m["id"]: m for m in self._enriched_mcp_servers()}
            srv = mcps.get(str(sid))
            has_tok = False
            if not srv:
                res = {"ok": False, "error": "Unknown MCP server"}
            elif srv.get("transport") == "builtin":
                res = {"ok": True, "status": 200, "tools": srv.get("tools_count", 0)}
                has_tok = True
            elif srv.get("transport") == "companion_mcp" or sid == "jarvis_ai":
                ext_url = os.environ.get("JARVIS_AI_MCP_URL", "").strip()
                if ext_url:
                    tok = self.vault.get_platform_secret("mcp:jarvis_ai").get("token", "")
                    has_tok = bool(tok)
                    res = call_http_mcp(ext_url, "tools/list", {}, bearer_token=tok)
                else:
                    res = {"ok": False, "error": "Companion JARVIS AI MCP links inside the Android APK (`com.example.jarvis`)."}
                tok_s = self.vault.get_platform_secret(f"mcp:{sid}").get("token", "")
                if not tok_s and (sid == "hfspace_video" or sid.startswith("hf_") or "mcp-hfspace" in str(srv.get("command_or_url") or "")):
                    tok_s = (
                        self.vault.get_platform_secret("mcp:huggingface").get("token")
                        or (self.vault.get_oauth_token("huggingface") or {}).get("access_token")
                        or self.vault.get_platform_secret("huggingface").get("token")
                        or ""
                    )
                res = call_stdio_mcp(srv.get("command_or_url", ""), "tools/list", {}, token=tok_s)
                has_tok = bool(tok_s)
            else:
                ov = self.vault.get_oauth_token(sid) or {}
                tok = self.vault.get_platform_secret(f"mcp:{sid}").get("token", "") or ov.get("access_token", "")
                if not tok and srv.get("auth_type") == "google_oauth":
                    tok = (self.vault.get_oauth_token("google_oauth") or {}).get("access_token", "")
                if not tok and (sid == "huggingface" or str(srv.get("command_or_url") or "").startswith("hfmodel://")):
                    tok = (
                        self.vault.get_platform_secret("mcp:huggingface").get("token")
                        or (self.vault.get_oauth_token("huggingface") or {}).get("access_token")
                        or self.vault.get_platform_secret("huggingface").get("token")
                        or ""
                    )
                has_tok = bool(tok)
                res = call_http_mcp(srv.get("command_or_url", ""), "tools/list", {}, bearer_token=tok)
            tools_arr = res.get("result", {}).get("tools", []) if isinstance(res.get("result"), dict) else []
            rpc_err = bool(isinstance(res, dict) and res.get("error"))
            ok = bool(res.get("ok", not rpc_err) and int(res.get("status") or 200) < 400 and not rpc_err)
            auth_type = str((srv or {}).get("auth_type") or "none")
            tr = str((srv or {}).get("transport") or "http")
            actually_authed = (tr == "builtin") or has_tok or (auth_type == "none")
            res["signed_in"] = ok and actually_authed
            if ok and actually_authed:
                cnt = len(tools_arr) if tools_arr else int((srv or {}).get("tools_count") or 0)
                if tools_arr:
                    self.db.update_mcp_tools_count(str(sid), len(tools_arr))
                self.db.set_setting(f"mcp_probed:{sid}", str(cnt))
                res["tools_count"] = cnt
                res["ok"] = True
            elif ok:
                # Reachable unauthenticated (e.g. HuggingFace anonymous mode) -> NOT signed in!
                cnt = len(tools_arr) if tools_arr else int((srv or {}).get("tools_count") or 0)
                self.db.set_setting(f"mcp_probed:{sid}", "")
                res["tools_count"] = cnt
                res["ok"] = True
            else:
                self.db.set_setting(f"mcp_probed:{sid}", "")
                res["ok"] = False
            self.emit_callback("onMcpProbed", str(sid), res)
        self._run_bg(_worker)

    def connect_mcp_auth_async(self, sid: str = "") -> None:
        """One-tap Jarvis-AI style MCP connector (Zero-Auth, Stdio Probe, Google OAuth, or RFC 7591 / CIMD PKCE)."""
        def _worker() -> None:
            msid = str(sid or "").strip()
            mcps = {m["id"]: m for m in self._enriched_mcp_servers()}
            srv = mcps.get(msid)
            if not srv:
                self.emit_callback("onMcpAuthDone", msid, {"ok": False, "error": f"Unknown MCP: {msid}"})
                return
            auth_type = str(srv.get("auth_type") or "none")
            cmd_url = str(srv.get("command_or_url") or "")
            if srv.get("transport") == "builtin":
                self.db.toggle_mcp_server(msid, True)
                self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "direct_open", "tools_count": srv.get("tools_count", 0), "message": f"{srv.get('name', msid)} ready!"})
                return
            if srv.get("transport") == "companion_mcp" or msid == "jarvis_ai":
                ext_url = os.environ.get("JARVIS_AI_MCP_URL", "").strip()
                if ext_url:
                    self.db.toggle_mcp_server(msid, True)
                    res_c = call_http_mcp(ext_url, "tools/list", {}, bearer_token=self.vault.get_platform_secret("mcp:jarvis_ai").get("token", ""))
                    t_c = res_c.get("result", {}).get("tools", []) if isinstance(res_c.get("result"), dict) else []
                    self.emit_callback("onMcpAuthDone", msid, {"ok": bool(t_c), "mode": "direct_open", "tools_count": len(t_c), "message": f"Connected JARVIS AI Companion MCP ({len(t_c)} tools)!"})
                else:
                    self.emit_callback("onMcpAuthDone", msid, {"ok": False, "mode": "token_required", "auth_url": "", "message": "Companion JARVIS AI MCP connects directly inside Android APK. On Linux, set JARVIS_AI_MCP_URL or paste a local HTTP MCP URL."})
                return
            if cmd_url.startswith("kaggle://"):
                tok_k = self.vault.get_platform_secret("mcp:kaggle").get("token", "")
                if not tok_k:
                    self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "token_required", "auth_url": "https://www.kaggle.com/settings/api", "message": "Copy your Kaggle API Token (KGAT_... or kaggle.json) from https://www.kaggle.com/settings/api and paste below!"})
                    return
                pr_k = call_http_mcp(cmd_url, "tools/call", {"name": "kaggle_list_kernels", "arguments": {"page": 1}}, bearer_token=tok_k)
                ok_k = bool(pr_k.get("ok") and int(pr_k.get("status") or 200) < 400)
                if ok_k:
                    self.db.toggle_mcp_server(msid, True)
                    self.db.set_setting(f"mcp_probed:{msid}", "7")
                    self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "direct_open", "signed_in": True, "tools_count": 7, "message": "Kaggle MCP connected & verified (7 tools)!"})
                else:
                    self.emit_callback("onMcpAuthDone", msid, {"ok": False, "mode": "token_required", "error": pr_k.get("error") or "Kaggle auth failed — paste valid KGAT_ token or kaggle.json."})
                return
            if cmd_url.startswith("colab://"):
                tok_c = self.vault.get_platform_secret("mcp:colab").get("token", "")
                if not tok_c.startswith("http"):
                    open_url_in_external_browser("https://colab.research.google.com/")
                    self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "token_required", "auth_url": "https://colab.research.google.com/", "message": "Copy the 1-Cell Colab MCP script in JarvisOS, run it on Colab, and paste the live https://...trycloudflare.com/mcp URL below!"})
                    return
                pr_c = call_http_mcp(tok_c, "tools/list", {})
                t_c = pr_c.get("result", {}).get("tools", []) if isinstance(pr_c.get("result"), dict) else []
                if pr_c.get("ok", True) and not pr_c.get("error"):
                    cnt_c = len(t_c) or 2
                    self.db.update_mcp_tools_count(msid, cnt_c)
                    self.db.toggle_mcp_server(msid, True)
                    self.db.set_setting(f"mcp_probed:{msid}", str(cnt_c))
                    self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "direct_open", "signed_in": True, "tools_count": cnt_c, "message": f"Colab GPU MCP connected ({cnt_c} tools)!"})
                else:
                    self.emit_callback("onMcpAuthDone", msid, {"ok": False, "mode": "token_required", "error": pr_c.get("error") or "Colab tunnel unreachable"})
                return
            if srv.get("transport") == "stdio":
                tok_s = self.vault.get_platform_secret(f"mcp:{msid}").get("token", "")
                if auth_type != "none" and not tok_s:
                    if srv.get("oauth_url"):
                        open_url_in_external_browser(str(srv["oauth_url"]))
                    self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "token_required", "auth_url": srv.get("oauth_url", ""), "message": "Paste API Key / Env Token below (or run via Termux Bridge)."})
                    return
                pr = call_stdio_mcp(cmd_url, "tools/list", {}, token=tok_s)
                t_arr = pr.get("result", {}).get("tools", []) if isinstance(pr.get("result"), dict) else []
                ok_s = bool(pr.get("ok", not pr.get("error")) and not pr.get("error"))
                if ok_s:
                    cnt = len(t_arr) if t_arr else int(srv.get("tools_count") or 0)
                    if t_arr:
                        self.db.update_mcp_tools_count(msid, len(t_arr))
                    self.db.toggle_mcp_server(msid, True)
                    self.db.set_setting(f"mcp_probed:{msid}", str(cnt))
                    self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "direct_open", "signed_in": True, "tools_count": cnt, "message": f"Connected Stdio MCP ({cnt} tools)!"})
                else:
                    self.emit_callback("onMcpAuthDone", msid, {"ok": False, "mode": "direct_open", "error": pr.get("error") or "Stdio probe failed — ensure npx/uvx installed."})
                return
            if auth_type == "none" and srv.get("transport") == "http":
                res = call_http_mcp(cmd_url, "tools/list", {})
                tools_arr = res.get("result", {}).get("tools", []) if isinstance(res.get("result"), dict) else []
                if tools_arr:
                    self.db.update_mcp_tools_count(msid, len(tools_arr))
                if res.get("ok", True) and int(res.get("status") or 200) < 400 and not res.get("error"):
                    cnt = len(tools_arr) if tools_arr else int(srv.get("tools_count") or 0)
                    self.db.toggle_mcp_server(msid, True)
                    self.db.set_setting(f"mcp_probed:{msid}", str(cnt))
                    self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "direct_open", "signed_in": True, "tools_count": cnt, "message": f"{srv.get('name', msid)} ready ({cnt} tools)"})
                    return
                if int(res.get("status") or 0) not in (401, 403):
                    self.emit_callback("onMcpAuthDone", msid, {"ok": False, "mode": "direct_open", "error": res.get("error") or f"HTTP {res.get('status')}"})
                    return
                # Catalog marked an OAuth server as 'none': auto-fall through to OAuth 2.1 DCR!
            if auth_type == "google_oauth" or msid in ("google_drive", "google_search_console", "stitch"):
                sm_map = {
                    "stitch": "basic",
                    "google_search_console": "search_analytics",
                    "google_analytics": "search_analytics",
                    "google_drive": "drive",
                }
                raw = json.loads(self.start_google_pkce_external_auth("", sm_map.get(msid, "basic")))
                self.emit_callback("onMcpAuthDone", msid, raw)
                return
            if msid == "github" and not self.vault.get_platform_secret("mcp:github").get("token"):
                gh_tok = self.vault.get_platform_secret("github").get("token", "")
                if gh_tok:
                    self.vault.set_platform_secret("mcp:github", {"token": gh_tok})
                    self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "vault_linked", "message": "Linked saved GitHub token cleanly!"})
                    return
                open_url_in_external_browser("https://github.com/settings/tokens/new?scopes=repo,read:user&description=JarvisOS")
                self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "token_required", "message": "Opened GitHub token page in browser — paste token once generated."})
                return
            if srv.get("transport") == "http" and cmd_url.startswith("http"):
                prep = prepare_mcp_oauth_pkce(
                    msid, cmd_url,
                    redirect_uri="http://127.0.0.1:48123/oauth/mcp-callback",
                    auth_type=auth_type,
                    oauth_url=str(srv.get("oauth_url") or ""),
                    force_oauth=(auth_type != "none"),
                )
                if prep.get("mode") == "direct_open":
                    self.db.toggle_mcp_server(msid, True)
                    self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "direct_open", "message": "Connected directly (no OAuth needed)!"})
                    return
                if prep.get("mode") == "browser_oauth" and prep.get("auth_url"):
                    open_url_in_external_browser(str(prep["auth_url"]))
                    self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "browser_oauth", "message": f"Opened {srv.get('name', msid)} OAuth in browser..."})
                    cb = wait_mcp_oauth_callback(self.vault, prep, port=48123)
                    if cb.get("ok"):
                        self.db.toggle_mcp_server(msid, True)
                        tok_n = self.vault.get_platform_secret(f"mcp:{msid}").get("token", "")
                        pr = call_http_mcp(cmd_url, "tools/list", {}, bearer_token=tok_n)
                        t_arr = pr.get("result", {}).get("tools", []) if isinstance(pr.get("result"), dict) else []
                        if t_arr:
                            self.db.update_mcp_tools_count(msid, len(t_arr))
                        if pr.get("ok", True) and int(pr.get("status") or 200) < 400 and not pr.get("error"):
                            cnt = len(t_arr) if t_arr else int(srv.get("tools_count") or 0)
                            self.db.set_setting(f"mcp_probed:{msid}", str(cnt))
                        cb["tools_count"] = len(t_arr)
                        cb["signed_in"] = True
                        cb["message"] = f"Connected & token saved ({len(t_arr)} tools)!" if t_arr else "Connected & token saved!"
                    self.emit_callback("onMcpProbed", msid, cb)
                    self.emit_callback("onExternalAuthCompleted", f"mcp:{msid}", bool(cb.get("ok")), cb.get("message") or cb.get("error") or "Done")
                    return
                if prep.get("mode") == "token_required" and prep.get("auth_url"):
                    open_url_in_external_browser(str(prep["auth_url"]))
                self.emit_callback("onMcpAuthDone", msid, prep)
                return
            self.emit_callback("onMcpAuthDone", msid, {"ok": True, "mode": "token_required", "message": "Paste token or configure command."})
        self._run_bg(_worker)

    def search_live_mcp_registry_async(self, query: str = "") -> None:
        """Query 7 real global universes (Official MCP, Docker, HF Spaces/Models, GitHub, npm, PyPI)."""
        def _worker() -> None:
            try:
                from jarvis_os_core.tools import search_universal_mcp_universe
                res = search_universal_mcp_universe(str(query or ""), limit_per_source=12)
            except Exception as exc:
                res = {"ok": False, "query": str(query or ""), "items": [], "error": str(exc)}
            self.emit_callback("onLiveMcpSearch", res)
        self._run_bg(_worker)

    def sync_antigem_mcp_async(self) -> None:
        self.sync_local_device_vault_async()

    def sync_local_device_vault_async(self) -> None:
        def _worker() -> None:
            rep = sync_brain(self.db, self.vault, import_local_tokens=True)
            self.emit_callback("onDeviceVaultSynced", {
                "ok": True,
                "platforms": rep.get("platforms_imported", []),
                "oauth": rep.get("oauth_imported", []),
                "mcp_imported": rep.get("mcp_imported", 0),
                "memories": rep.get("memories_imported", 0),
            })
        self._run_bg(_worker)

    def save_note(self, title: str = "Note", body: str = "") -> None:
        self.db.upsert_note(str(title or "Note"), str(body or ""))

    def save_memory(self, title: str = "", content: str = "") -> str:
        self.db.save_memory(str(title or "Memory"), str(content or ""))
        return json.dumps(self.db.list_memories(""), ensure_ascii=False)

    def delete_memory(self, mid: str = "") -> str:
        self.db.delete_memory(str(mid))
        return json.dumps(self.db.list_memories(""), ensure_ascii=False)

    def search_memories(self, query: str = "") -> str:
        return json.dumps(self.db.search_memories(str(query or "")), ensure_ascii=False)

    def backup_memories_to_sdcard(self) -> str:
        bkp_dir = DATA_DIR / "backups"
        path = export_backup_archive(self.db, self.vault, bkp_dir)
        # Also mirror clean JSON to Downloads on desktop if present
        dl_dir = Path.home() / "Downloads"
        if dl_dir.is_dir():
            try:
                dl_copy = dl_dir / "jarvis_os_backup.json"
                shutil.copy2(path, dl_copy)
                path = dl_copy
            except Exception:
                pass
        return json.dumps({"ok": True, "path": str(path)}, ensure_ascii=False)

    def restore_memories_from_sdcard(self) -> str:
        candidates = [
            Path.home() / "Downloads" / "jarvis_os_backup.json",
            DATA_DIR / "backups",
        ]
        target: Path | None = None
        if candidates[0].is_file():
            target = candidates[0]
        elif candidates[1].is_dir():
            files = sorted(candidates[1].glob("*.json"), key=lambda p: p.stat().st_mtime, reverse=True)
            if files:
                target = files[0]
        if not target or not target.is_file():
            return json.dumps({"ok": False, "error": "No backup JSON found in ~/Downloads or ~/.jarvis-os/backups"})
        try:
            data = json.loads(target.read_text(encoding="utf-8"))
            restored = 0
            for m in data.get("memories", []):
                if m.get("content"):
                    self.db.save_memory(m.get("title", "Memory"), m["content"], scope=m.get("scope", "global"), mode=m.get("mode", "always"))
                    restored += 1
            for s in data.get("skills", []):
                if s.get("name"):
                    self.db.save_skill(s["name"], s.get("description", ""), s.get("instructions", ""), skill_id=s.get("id", ""))
                    restored += 1
            return json.dumps({"ok": True, "restored": restored, "path": str(target)}, ensure_ascii=False)
        except Exception as exc:
            return json.dumps({"ok": False, "error": str(exc)})

    def restore_checkpoint(self, thread_id: str = "", message_id: str = "") -> str:
        files = self.db.restore_file_checkpoint(str(thread_id), str(message_id))
        return json.dumps({"ok": True, "restored": files}, ensure_ascii=False)

    def list_saved_accounts(self) -> str:
        return json.dumps(self.db.list_saved_accounts(""), ensure_ascii=False)

    def upsert_saved_account(
        self,
        email: str = "",
        name: str = "",
        provider: str = "google",
        plan_label: str = "",
        token_value: str = "",
        activate: bool = True,
    ) -> str:
        self.db.upsert_saved_account(
            email=str(email or ""),
            name=str(name or ""),
            provider=str(provider or "google"),
            plan_label=str(plan_label or ""),
            token_value=str(token_value or ""),
            activate=bool(activate),
        )
        return self.list_saved_accounts()

    def switch_saved_account(self, aid: str = "") -> str:
        self.db.switch_saved_account(str(aid))
        return self.list_saved_accounts()

    def sign_out_saved_account(self, prov: str = "google") -> str:
        self.db.sign_out_saved_account(str(prov or "google"))
        return self.list_saved_accounts()

    def delete_saved_account(self, aid: str = "") -> str:
        self.db.delete_saved_account(str(aid))
        return self.list_saved_accounts()

    def save_skill(self, name: str = "", desc: str = "", instr: str = "") -> str:
        self.db.save_skill(str(name), str(desc), str(instr))
        return json.dumps(self.db.list_skills(), ensure_ascii=False)

    def delete_skill(self, sid: str = "") -> str:
        self.db.delete_skill(str(sid))
        return json.dumps(self.db.list_skills(), ensure_ascii=False)

    def save_slash_command(self, cmd: str = "", title: str = "", tmpl: str = "") -> str:
        self.db.save_slash_command(str(cmd), str(title), str(tmpl))
        return json.dumps(self.db.list_slash_commands(), ensure_ascii=False)

    def delete_slash_command(self, cmd: str = "") -> str:
        return json.dumps(self.db.delete_slash_command(str(cmd)), ensure_ascii=False)

    def install_git_tool_async(self, repo_url: str = "", name: str = "", usage_hint: str = "", setup_cmd: str = "") -> None:
        def _worker() -> None:
            res = self.agent.tools.execute(
                "install_git_tool",
                {
                    "repo_url": str(repo_url),
                    "name": str(name),
                    "usage_hint": str(usage_hint),
                    "setup_cmd": str(setup_cmd),
                },
                thread_id="git_tool",
                turn_msg_id="git_tool",
                edited_files=[],
            )
            self.emit_callback("onGitToolInstalled", res)
        self._run_bg(_worker)

    def search_skills_catalog_json(self, query: str = "", kind: str = "all", limit: int = 40, offset: int = 0) -> str:
        res = search_skills_catalog(str(query or ""), str(kind or "all"), int(limit or 40), int(offset or 0))
        res["repos"] = get_skills_catalog_summary().get("repos", [])
        return json.dumps(res, ensure_ascii=False)

    def activate_catalog_skill_json(self, item_id: str = "", kind: str = "") -> str:
        res = self.agent.tools.execute(
            "use_skill_plugin",
            {"op": "activate", "item_id": str(item_id or ""), "kind": str(kind or "")},
            thread_id="skills_catalog",
            turn_msg_id="skills_catalog",
            edited_files=[],
        )
        res["skills"] = self.db.list_skills()
        return json.dumps(res, ensure_ascii=False)

    def get_cloud_auth_status_json(self) -> str:
        return json.dumps(get_cloud_status(self.db, self.vault), ensure_ascii=False)

    def cloud_email_login_async(self, email: str = "", password: str = "", display_name: str = "", mode: str = "") -> None:
        def _worker() -> None:
            res = cloud_login_and_sync(self.db, self.vault, str(email or ""), str(password or ""), str(display_name or ""))
            self.emit_callback("onCloudSyncCompleted", res)
        self._run_bg(_worker)

    def cloud_sync_now_async(self, op: str = "sync") -> None:
        def _worker() -> None:
            res = cloud_sync_now(self.db, self.vault, op=str(op or "sync"))
            self.emit_callback("onCloudSyncCompleted", res)
        self._run_bg(_worker)

    # --- 7. Permissions & External Browser OAuth ---
    def request_all_files_access(self) -> None:
        self.emit_callback("onNativeStateRefresh", self._permissions_dict())

    def open_accessibility_settings(self) -> None:
        self.emit_callback("_desktopToast", "Linux Desktop automation & PTY shell ready (X11/Wayland/xdotool).")
        self.emit_callback("onNativeStateRefresh", self._permissions_dict())

    def get_permission_status(self) -> str:
        return json.dumps(self._permissions_dict(), ensure_ascii=False)

    def open_in_external_browser(self, url: str = "") -> None:
        open_url_in_external_browser(str(url or ""))

    def open_external_auth_url(self, url: str = "", provider_id: str = "google_oauth") -> None:
        clean_url = str(url or "").strip()
        if clean_url:
            open_url_in_external_browser(clean_url)

    def sync_google_from_companion(self) -> str:
        from jarvis_os_core.oauth import import_local_cli_oauth
        imported = import_local_cli_oauth(self.vault)
        go = self.vault.get_oauth_token("google_oauth") or {}
        synced = bool(go.get("access_token") or go.get("refresh_token"))
        if synced and go.get("email"):
            self.db.upsert_saved_account(go["email"], go.get("name") or go["email"], provider="google", plan_label="Google OAuth", secret_ref=str(go.get("access_token") or ""), activate=True)
        return json.dumps({
            "ok": True,
            "synced": synced,
            "installed": False,
            "email": go.get("email", ""),
            "name": go.get("name", ""),
            "imported": imported,
        }, ensure_ascii=False)

    def start_jarvis_ai_google_sign_in(self, scope_mode: str = "youtube") -> str:
        # On Linux Desktop (.deb), launch standard Chrome loopback PKCE Google Sign-In
        return self.start_google_pkce_external_auth("", str(scope_mode or "youtube"))

    def start_google_pkce_external_auth(self, client_id: str = "", scope_mode: str = "youtube") -> str:
        raw_sm = str(scope_mode or "youtube").strip().lower()
        clean_sm = raw_sm.replace("_loopback", "") if raw_sm.endswith("_loopback") else raw_sm
        cid = (str(client_id or "").strip() or self.db.get_setting("google_oauth_client_id", "") or detect_local_google_client().get("client_id", "")).strip()
        if not cid:
            return json.dumps({"ok": False, "error": "Enter Google OAuth Client ID first or drop client_secret_*.json in Downloads."})
        try:
            self.db.set_setting("google_oauth_client_id", cid)
            csec = self.db.get_setting("google_oauth_client_secret", "") or detect_local_google_client().get("client_secret", "")
            auth_info = build_google_pkce_auth_url(cid, redirect_uri="http://127.0.0.1:48123/oauth2callback", scope_mode=clean_sm or "youtube")
            open_url_in_external_browser(auth_info["auth_url"])

            def _wait_cb() -> None:
                res = wait_google_pkce_callback(
                    self.vault,
                    cid,
                    auth_info["code_verifier"],
                    auth_info["state"],
                    port=48123,
                    client_secret=csec,
                    expected_scope=auth_info.get("scope", ""),
                )
                if res.get("ok") and res.get("email"):
                    tok_acc = (self.vault.get_oauth_token("google_oauth") or {}).get("access_token", "")
                    self.db.upsert_saved_account(res["email"], res.get("name") or res["email"], provider="google", plan_label="Google OAuth", secret_ref=tok_acc, activate=True)
                self.emit_callback("onExternalAuthCompleted", "google_oauth", bool(res.get("ok")), str(res.get("error") or res.get("email") or "Signed in"))

            self._run_bg(_wait_cb)
            return json.dumps({"ok": True, "mode": "loopback_pkce", "redirect_uri": auth_info["redirect_uri"], "client_id": cid})
        except Exception as exc:
            return json.dumps({"ok": False, "error": str(exc)})

    def start_github_device_auth_async(self, client_id: str = "") -> None:
        def _worker() -> None:
            cid = str(client_id or "").strip()
            if not cid:
                self.emit_callback("onGithubDeviceCode", {"ok": False, "error": "Enter GitHub OAuth App Client ID first or paste a GitHub PAT token."})
                return
            self.db.set_setting("github_oauth_client_id", cid)
            try:
                dev = start_github_device_flow(cid)
                u_code = dev.get("user_code", "")
                v_uri = dev.get("verification_uri", "https://github.com/login/device")
                self.copy_text(u_code)
                self.emit_callback("onGithubDeviceCode", {"ok": True, "user_code": u_code, "uri": v_uri})
                open_url_in_external_browser(v_uri)
                res = poll_github_device_token(self.vault, cid, dev["device_code"], interval=int(dev.get("interval", 5)))
                self.emit_callback("onExternalAuthCompleted", "github_oauth", bool(res.get("ok")), str(res.get("error", "Signed in")))
            except Exception as exc:
                self.emit_callback("onGithubDeviceCode", {"ok": False, "error": str(exc)})
        self._run_bg(_worker)

    # --- 8. AntiGravity CLI, Bridge & AntiGem Chats ---
    def get_agy_status_async(self, force_refresh: bool = False) -> None:
        self._run_bg(lambda: self.emit_callback("onAgyStatus", self.agent.agy.get_status(force_refresh=bool(force_refresh))))

    def start_antigravity_engine_async(self, thread_id: str = "") -> None:
        def _worker() -> None:
            self.db.set_setting("active_agent", "antigravity")
            caps = self._probe_caps_dict()
            agy = self.agent.agy.get_status(force_refresh=True)
            active_mod = str(agy.get("active_model") or "gemini-4-hydrogen-xhigh")
            if str(thread_id or "").strip() and agy.get("connected"):
                self.db.switch_thread_model(str(thread_id).strip(), "antigravity", active_mod)
            self.emit_callback("onTerminalCaps", caps)
            self.emit_callback("onAntigravityStarted", {
                "ok": True,
                "bridge_live": True,
                "agy_status": agy,
                "active_model": active_mod,
            })
        self._run_bg(_worker)

    def start_agy_login_async(self, add_account: bool = False) -> None:
        def _worker() -> None:
            res = self.agent.agy.start_login(add_account=bool(add_account))
            if res.get("login_url"):
                open_url_in_external_browser(str(res["login_url"]))
            self.emit_callback("onAgyLoginStarted", res)
        self._run_bg(_worker)

    def get_agy_login_status_async(self) -> None:
        self._run_bg(lambda: self.emit_callback("onAgyLoginStatus", self.agent.agy.get_login_status()))

    def submit_agy_code_async(self, code: str = "") -> None:
        def _worker() -> None:
            res = self.agent.agy.submit_login_code(str(code or ""))
            st = self.agent.agy.get_status(force_refresh=True)
            self.emit_callback("onAgyCodeDone", res)
            self.emit_callback("onAgyStatus", st)
        self._run_bg(_worker)

    def switch_agy_account_async(self, email_or_id: str = "") -> None:
        def _worker() -> None:
            res = self.agent.agy.switch_account(str(email_or_id or ""))
            st = self.agent.agy.get_status(force_refresh=True)
            self.emit_callback("onAgyAccountSwitched", res)
            self.emit_callback("onAgyStatus", st)
        self._run_bg(_worker)

    def snapshot_agy_account_async(self) -> None:
        def _worker() -> None:
            self.agent.agy.snapshot_account()
            self.emit_callback("onAgyStatus", self.agent.agy.get_status(force_refresh=False))
        self._run_bg(_worker)

    def delete_agy_account_async(self, email_or_id: str = "") -> None:
        def _worker() -> None:
            self.agent.agy.delete_account(str(email_or_id or ""))
            self.emit_callback("onAgyStatus", self.agent.agy.get_status(force_refresh=False))
        self._run_bg(_worker)

    def check_agy_update_async(self) -> None:
        def _worker() -> None:
            agy_bin = _find_cli_binary("agy")
            if not agy_bin:
                res = self.agent.tools.tasks.run("curl -fsSL https://antigravity.google/cli/install.sh | bash", timeout_sec=90)
                self.emit_callback("onAgyCheckDone", {**res, "output": (res.get("stdout", "") + "\n" + res.get("stderr", "")).strip()})
                return
            try:
                p = subprocess.run([agy_bin, "update"], capture_output=True, text=True, timeout=60)
                out = ((p.stdout or "") + "\n" + (p.stderr or "")).strip()
                self.emit_callback("onAgyCheckDone", {"ok": p.returncode == 0, "output": out, "agy_version": self.agent.agy.get_status(True).get("version", "")})
            except Exception as exc:
                self.emit_callback("onAgyCheckDone", {"ok": False, "error": str(exc)})
        self._run_bg(_worker)

    def connect_termux_async(self, launch_app: bool = False) -> None:
        self._run_bg(lambda: self.emit_callback("onTermuxConnectState", {
            "ok": True,
            "connected": True,
            "bridge_url": "local-linux-native",
            "message": "Native Linux Desktop Bridge is LIVE directly on your PC!",
        }))

    def wake_termux_serve_intent(self) -> str:
        return json.dumps({"ok": True, "method": "linux_native", "message": "Native Linux Bridge already LIVE."})

    def wake_and_sync_bridge_async(self) -> None:
        def _worker() -> None:
            caps = self._probe_caps_dict()
            agy = self.agent.agy.get_status(force_refresh=True)
            self.emit_callback("onTerminalCaps", caps)
            self.emit_callback("onAgyStatus", agy)
            self.emit_callback("onBridgeSynced", {
                "ok": True,
                "bridge_live": True,
                "bridge_url": "local-linux-native",
                "bridge_version": __version__,
                "caps": caps,
                "agy_status": agy,
            })
        self._run_bg(_worker)

    def sync_from_termux_daemon_async(self) -> None:
        def _worker() -> None:
            rep = sync_brain(self.db, self.vault, import_local_tokens=True)
            self.emit_callback("_desktopToast", f"Brain Synced cleanly ({rep.get('memories_imported', 0)} memories, {rep.get('skills_imported', 0)} skills).")
        self._run_bg(_worker)

    def import_antigem_chats_async(self, chat_id: str = "", sync_recent: bool = True) -> None:
        def _worker() -> None:
            sessions = list_antigem_sessions(limit=20)
            imported = 0
            cid = str(chat_id or "").strip()
            if cid:
                res = export_antigem_chat(chat_id=cid, max_messages=120)
                if res.get("ok") and res.get("messages"):
                    self.db.create_thread(title=res.get("title") or "Imported Chat", project_name="antigem", backend_source="antigem", thread_id=f"ag_{cid[:12]}")
                    imported = 1
            self.emit_callback("onAntigemChatsImported", {"ok": True, "imported": imported, "available": len(sessions)})
        self._run_bg(_worker)

    def get_antigem_sessions_json(self) -> str:
        return json.dumps({"ok": True, "sessions": list_antigem_sessions(limit=30)}, ensure_ascii=False)

    # --- 9. Terminal, PTY, CLI & Files/IDE ---
    def _probe_caps_dict(self) -> dict[str, Any]:
        tasks_rep = self.agent.tools.tasks.manage("list")
        bg_count = len([t for t in tasks_rep.get("tasks", []) if not t.get("done")])
        bins = {b: bool(_find_cli_binary(b)) for b in ("python3", "node", "git", "bash", "curl", "agy", "aider", "opencode", "claude", "codex", "gemini", "su")}
        return {
            "ok": True,
            "bridge_live": True,
            "bridge_version": __version__,
            "pty_native": True,
            "busybox": False,
            "all_files_granted": True,
            "rish": bool(_find_cli_binary("rish")),
            "cwd": self.agent.tools.tasks.get_cwd(),
            "runner": self.db.get_setting("terminal_runner", "auto") or "linux_pty",
            "bg_tasks": bg_count,
            **bins,
        }

    def probe_terminal_caps_async(self) -> None:
        self._run_bg(lambda: self.emit_callback("onTerminalCaps", self._probe_caps_dict()))

    def run_terminal_cmd(self, cmd: str = "") -> str:
        return json.dumps(self.agent.tools.tasks.run(str(cmd or "")), ensure_ascii=False)

    def run_terminal_async(self, cmd: str = "", cwd: str = "", background: bool = False) -> None:
        def _worker() -> None:
            res = self.agent.tools.tasks.run(str(cmd or ""), cwd=str(cwd or ""), background=bool(background))
            self.emit_callback("onTerminalDone", res)
        self._run_bg(_worker)

    def manage_terminal_task(self, action: str = "list", task_id: str = "", text_input: str = "") -> str:
        act = "status" if action == "logs" else str(action or "list")
        return json.dumps(self.agent.tools.tasks.manage(act, str(task_id or ""), str(text_input or "")), ensure_ascii=False)

    def start_pty_session_async(self, requested_mode: str = "", rows: int = 32, cols: int = 80) -> None:
        def _worker() -> None:
            try:
                cwd = self.db.get_setting("terminal_cwd", "") or self.agent.tools.tasks.get_cwd()
                res = self.pty_mgr.start(cwd=cwd, rows=int(rows or 32), cols=int(cols or 80))
                sid = res.get("session_id", "")
                self.emit_callback("onTerminalSessionStarted", res)
                if sid:
                    self._pty_threads[sid] = True
                    while self._pty_threads.get(sid):
                        io_res = self.pty_mgr.io(sid, "")
                        if io_res is None:
                            break
                        chunk = io_res.get("output") or ""
                        if chunk:
                            self.emit_callback("onTerminalStream", sid, chunk)
                        if io_res.get("done"):
                            self.emit_callback("onTerminalSessionExit", sid, int(io_res.get("exit_code", 0)))
                            break
                        time.sleep(0.045)
            except Exception as exc:
                self.emit_callback("onTerminalSessionStarted", {"ok": False, "error": str(exc)})
        self._run_bg(_worker)

    def send_pty_input(self, session_id: str = "", data: str = "") -> bool:
        sess = self.pty_mgr.sessions.get(str(session_id))
        if not sess:
            return False
        sess.write(str(data or ""))
        return True

    def send_pty_signal(self, session_id: str = "", sig: int = 2) -> None:
        sess = self.pty_mgr.sessions.get(str(session_id))
        if not sess:
            return
        if int(sig) == 2:
            sess.write("\x03")
        elif int(sig) == 20:
            sess.write("\x1a")
        else:
            try:
                os.killpg(os.getpgid(sess.proc.pid), int(sig))
            except Exception:
                pass

    def resize_pty(self, session_id: str = "", rows: int = 32, cols: int = 80) -> None:
        self.pty_mgr.resize(str(session_id), int(rows or 32), int(cols or 80))

    def close_pty_session(self, session_id: str = "") -> None:
        sid = str(session_id or "")
        self._pty_threads[sid] = False
        self.pty_mgr.close(sid)

    def run_cli_via_bridge_async(self, cli_name: str = "agy", args_json: str = "[]", cwd: str = "") -> None:
        def _worker() -> None:
            cli = str(cli_name or "agy").strip()
            try:
                args = json.loads(args_json or "[]")
            except Exception:
                args = []
            if cli == "install_agy":
                res = self.agent.tools.tasks.run("curl -fSL --connect-timeout 20 --max-time 600 https://antigravity.google/cli/install.sh | bash", timeout_sec=600)
                self.emit_callback("onCliRunDone", {**res, "output": (res.get("stdout", "") + "\n" + res.get("stderr", "")).strip()})
                return
            bin_path = _find_cli_binary(cli)
            if not bin_path:
                self.emit_callback("onCliRunDone", {"ok": False, "exit_code": 127, "error": f"{cli} binary not found in PATH or ~/.local/bin"})
                return
            try:
                p = subprocess.run([bin_path, *[str(a) for a in args]], cwd=(str(cwd).strip() or None), capture_output=True, text=True, timeout=45)
                out = ((p.stdout or "") + "\n" + (p.stderr or "")).strip()[:4000]
                self.emit_callback("onCliRunDone", {"ok": p.returncode == 0, "exit_code": p.returncode, "bin": bin_path, "output": out})
            except Exception as exc:
                self.emit_callback("onCliRunDone", {"ok": False, "error": str(exc)})
        self._run_bg(_worker)

    def get_hot_gate_status(self) -> str:
        return json.dumps(self.agent.tools._handle_hot_gate({"op": "status"}), ensure_ascii=False)

    def hot_gate_action(self, op: str = "status", args_json: str = "{}") -> str:
        try:
            obj = json.loads(args_json or "{}")
            if not isinstance(obj, dict):
                obj = {}
        except Exception:
            obj = {}
        if op:
            obj["op"] = str(op)
        res = self.agent.tools._handle_hot_gate(obj)
        return json.dumps(res, ensure_ascii=False)

    def install_agy_native_async(self) -> None:
        def _worker() -> None:
            self.emit_callback("onNativeAgyProgress", {"pct": 10, "message": "Running official Antigravity CLI installer (600s)..."})
            res = self.agent.tools.tasks.run("curl -fSL --connect-timeout 20 --max-time 600 https://antigravity.google/cli/install.sh | bash", timeout_sec=600)
            out = (res.get("stdout", "") + "\n" + res.get("stderr", "")).strip()
            self.emit_callback("onNativeAgyDone", {**res, "output": out})
        self._run_bg(_worker)

    def launch_hybrid_setup_async(self, include_agy: bool = True) -> None:
        if include_agy:
            self.install_agy_native_async()
        else:
            self.emit_callback("onHybridSetupDone", {"ok": True, "mode": "desktop", "message": "Linux Desktop Core active cleanly!"})

    def open_mini_app(self, slug: str = "") -> None:
        st = self.agent.tools._handle_hot_gate({"op": "list_mini_apps"})
        for a in st.get("mini_apps") or []:
            if a.get("slug") == slug and a.get("path"):
                self.open_external_auth_url(Path(a["path"]).as_uri(), "mini_app")
                return

    def open_youtube_studio_browser(self) -> None:
        self.open_external_auth_url("https://studio.youtube.com", "youtube_studio")

    def open_terminal_app_pkg(self, pkg_name: str = "") -> None:
        for term in ("x-terminal-emulator", "xfce4-terminal", "lxterminal", "gnome-terminal", "konsole", "xterm"):
            tb = shutil.which(term)
            if tb:
                try:
                    subprocess.Popen([tb], start_new_session=True)
                    return
                except Exception:
                    pass
        self.emit_callback("_desktopToast", "Use the built-in JarvisOS Terminal tab right here!")

    def list_files(self, dir_path: str = "") -> str:
        raw = str(dir_path or "").strip()
        target = Path(raw) if raw else Path(self.agent.tools.tasks.get_cwd() or Path.home())
        if not target.is_dir():
            target = Path.home()
        entries = []
        try:
            children = sorted(target.iterdir(), key=lambda p: (not p.is_dir(), p.name.lower()))
            for child in children[:150]:
                try:
                    size = child.stat().st_size if child.is_file() else 0
                except Exception:
                    size = 0
                entries.append({
                    "name": child.name,
                    "path": str(child),
                    "isDir": child.is_dir(),
                    "size": size,
                })
        except Exception:
            pass
        return json.dumps({"ok": True, "all_files_granted": True, "cwd": str(target), "entries": entries}, ensure_ascii=False)

    def read_file_text(self, file_path: str = "") -> str:
        res = self.agent.tools.execute("read_file", {"path": str(file_path or "")}, "ide", "ide", [])
        return json.dumps(res, ensure_ascii=False)

    def save_file_text(self, file_path: str = "", content: str = "") -> str:
        res = self.agent.tools.execute("write_file", {"path": str(file_path or ""), "content": str(content or "")}, "ide", "ide", [])
        return json.dumps(res, ensure_ascii=False)

    # --- 10. Browser Preview & Automation ---
    def show_embedded_browser(self, visible: bool = False, url: str = "") -> None:
        if visible and url:
            self._browser_logs.append({"ts": time.time(), "level": "INFO", "msg": f"Navigate: {url}"})
            self.emit_callback("onBrowserUrlChange", str(url))
        if self._on_toggle_browser_preview:
            try:
                self._on_toggle_browser_preview(bool(visible), str(url or ""))
            except Exception:
                pass

    def browser_exec(self, op: str = "snapshot", url: str = "", ref: str = "", text: str = "", script: str = "") -> str:
        res = self.agent.tools.browser.action(op=str(op or "snapshot"), url=str(url or ""), ref=str(ref or ""), text=str(text or ""), script=str(script or ""))
        if op == "open" and res.get("url"):
            self.emit_callback("onBrowserUrlChange", res["url"])
        return json.dumps(res, ensure_ascii=False)

    def get_browser_console_logs(self) -> str:
        return json.dumps(list(self._browser_logs), ensure_ascii=False)

    def save_browser_session_cookies(self, raw_url: str = "", cookie_header: str = "") -> str:
        res = self.agent.tools.browser.save_session_cookies(str(raw_url or self.agent.tools.browser.url), str(cookie_header or ""))
        return json.dumps(res, ensure_ascii=False)

    def list_browser_saved_sites(self) -> str:
        return json.dumps(self.agent.tools.browser.list_saved_sites(), ensure_ascii=False)

    def clear_browser_site_cookies(self, host_or_url: str = "") -> str:
        return json.dumps(self.agent.tools.browser.clear_site_cookies(str(host_or_url or "")), ensure_ascii=False)

    def run_browser_action(self, op: str = "", url: str = "", ref: str = "", text: str = "", script: str = "") -> str:
        res = self.agent.tools.browser.action(op=str(op or ""), url=str(url or ""), ref=str(ref or ""), text=str(text or ""), script=str(script or ""))
        return json.dumps(res, ensure_ascii=False)

    def _ext_store_path(self) -> Path:
        return self.db.db_path.parent / "browser_extensions.json"

    def _load_desktop_extensions(self) -> list[dict[str, Any]]:
        try:
            p = self._ext_store_path()
            if p.is_file():
                d = json.loads(p.read_text(encoding="utf-8", errors="ignore"))
                if isinstance(d, list):
                    return d
        except Exception:
            pass
        return []

    def _save_desktop_extensions(self, items: list[dict[str, Any]]) -> None:
        try:
            self._ext_store_path().write_text(json.dumps(items, ensure_ascii=False, indent=2), encoding="utf-8")
        except Exception:
            pass

    def list_browser_extensions_json(self) -> str:
        items = self._load_desktop_extensions()
        return json.dumps({
            "ok": True,
            "engine": "Desktop Playwright / BrowserController (Light Low-RAM Profile)",
            "headless_ready": True,
            "items": items,
        }, ensure_ascii=False)

    def install_browser_extension_async(self, name_or_source: str = "", code_or_url: str = "") -> None:
        def _job() -> None:
            src = str(code_or_url or name_or_source or "").strip()
            nm = str(name_or_source or "").strip() or "Custom Extension / Script"
            if not src:
                self.emit_callback("onBrowserExtensionUpdated", {"ok": False, "error": "URL, file path, or JS code required"})
                return
            items = self._load_desktop_extensions()
            eid = "us_" + re.sub(r"[^a-z0-9]+", "_", nm.lower()).strip("_")
            entry = {"id": eid, "name": nm, "version": "script", "source": src[:500], "enabled": True, "type": "userscript"}
            items = [x for x in items if x.get("id") != eid]
            items.insert(0, entry)
            self._save_desktop_extensions(items)
            self.emit_callback("onBrowserExtensionUpdated", {"ok": True, "id": eid, "name": nm, "message": f"Saved browser extension '{nm}'"})
        threading.Thread(target=_job, daemon=True).start()

    def toggle_browser_extension(self, ext_id: str = "", action: str = "toggle") -> str:
        act = str(action or "toggle").strip().lower()
        items = self._load_desktop_extensions()
        nxt: list[dict[str, Any]] = []
        for it in items:
            if str(it.get("id")) == str(ext_id):
                if act in ("remove", "uninstall"):
                    continue
                it["enabled"] = not bool(it.get("enabled", True))
            nxt.append(it)
        self._save_desktop_extensions(nxt)
        return self.list_browser_extensions_json()

    # --- 11. Speech, Clipboard, Floating Orb & Hybrid Monetag Ads Parity ---
    def speak_text(self, text: str = "") -> None:
        clean = str(text or "").strip()[:800]
        if not clean:
            return
        def _run_tts() -> None:
            try:
                from jarvis_os_core.voice_tts import synthesize_best_voice
                mp3, _words, _prov = synthesize_best_voice(clean, vault=self.vault, db=self.db)
                if len(mp3) > 512:
                    import tempfile
                    is_wav = mp3[:4] == b"RIFF"
                    fd, tmp_audio = tempfile.mkstemp(prefix="jarvis_tts_", suffix=".wav" if is_wav else ".mp3")
                    os.close(fd)
                    Path(tmp_audio).write_bytes(mp3)
                    players = (
                        (["aplay", "-q"], ["paplay"], ["ffplay", "-nodisp", "-autoexit", "-loglevel", "quiet"], ["mpv", "--no-video", "--really-quiet"], ["cvlc", "--play-and-exit", "--quiet"])
                        if is_wav else
                        (["mpg123", "-q"], ["ffplay", "-nodisp", "-autoexit", "-loglevel", "quiet"], ["mpv", "--no-video", "--really-quiet"], ["cvlc", "--play-and-exit", "--quiet"])
                    )
                    for player in players:
                        pb = shutil.which(player[0])
                        if pb:
                            try:
                                subprocess.run([pb, *player[1:], tmp_audio], timeout=35, check=False)
                                Path(tmp_audio).unlink(missing_ok=True)
                                return
                            except Exception:
                                pass
                    Path(tmp_audio).unlink(missing_ok=True)
            except Exception:
                pass
            for tts_cmd in ("espeak-ng", "espeak", "spd-say"):
                tb = shutil.which(tts_cmd)
                if tb:
                    try:
                        subprocess.Popen([tb, clean], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                        return
                    except Exception:
                        pass
        self._run_bg(_run_tts)

    def stop_speaking(self) -> None:
        for proc_name in ("mpg123", "ffplay", "mpv", "espeak-ng", "espeak"):
            if shutil.which("pkill"):
                try:
                    subprocess.run(["pkill", "-x", proc_name], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                except Exception:
                    pass

    def set_voice_config(self, tts_provider: str = "auto_neural", eleven_voice_id: str = "K24eC7JpUgk8zMtQYrpV", edge_voice_name: str = "hi-IN-MadhurNeural", eleven_key: str = "") -> str:
        if tts_provider and tts_provider.strip():
            self.db.set_setting("tts_provider", tts_provider.strip())
        if eleven_voice_id and eleven_voice_id.strip():
            self.db.set_setting("elevenlabs_voice_id", eleven_voice_id.strip())
        if edge_voice_name and edge_voice_name.strip():
            self.db.set_setting("jarvis_voice_name", edge_voice_name.strip())
        if eleven_key and eleven_key.strip():
            k = eleven_key.strip()
            self.vault.set_platform_secret("elevenlabs", {"token": k})
            self.vault.set_platform_secret("mcp:elevenlabs", {"token": k})
        return json.dumps({
            "ok": True,
            "tts_provider": self.db.get_setting("tts_provider", "auto_neural"),
            "elevenlabs_voice_id": self.db.get_setting("elevenlabs_voice_id", "K24eC7JpUgk8zMtQYrpV"),
            "jarvis_voice_name": self.db.get_setting("jarvis_voice_name", "hi-IN-MadhurNeural"),
        })

    def get_offline_voice_status(self) -> str:
        from jarvis_os_core.voice_tts import get_offline_voice_status
        return json.dumps(get_offline_voice_status(), ensure_ascii=False)

    def download_offline_voice_pack(self, pack_id: str = "piper_rohan") -> str:
        pid = (pack_id or "piper_rohan").strip() or "piper_rohan"
        def _dl() -> None:
            try:
                from jarvis_os_core.voice_tts import download_offline_voice_pack
                self.emit_callback("onOfflineVoiceProgress", pid, 15, f"Downloading {pid}...")
                res = download_offline_voice_pack(pid)
                ok = bool(res.get("ok"))
                self.emit_callback("onOfflineVoiceProgress", pid, 100 if ok else -1, "Offline neural voice ready!" if ok else "Download failed")
            except Exception as exc:
                self.emit_callback("onOfflineVoiceProgress", pid, -1, str(exc))
        self._run_bg(_dl)
        return json.dumps({"started": True, "pack_id": pid})

    def share_chat_export(self, thread_id: str = "", mode: str = "html") -> str:
        try:
            th = self.db.get_thread(thread_id)
            if not th:
                return json.dumps({"ok": False, "error": "Thread not found"})
            msgs = self.db.get_messages(thread_id)
            title = str(th.get("title") or "JarvisOS Chat")
            slug = re.sub(r"[^a-zA-Z0-9_-]+", "_", title)[:28] or "chat"
            slim_msgs = [{
                "id": m.get("id", ""), "role": m.get("role", "user"), "content": m.get("content", ""),
                "provider_id": m.get("provider_id", ""), "model_id": m.get("model_id", ""), "created_at": m.get("created_at", 0)
            } for m in msgs[-20:]]
            pkg = {"ok": True, "format": "jarvis_chat_v1", "thread": th, "messages": slim_msgs}
            import base64 as _b64
            b64 = _b64.urlsafe_b64encode(json.dumps(pkg).encode("utf-8")).decode("ascii").rstrip("=")
            deep_url = f"jarvisos://chat?d={b64}" if len(b64) <= 3400 else "https://jarvis-app-one-amber.vercel.app"
            m_norm = (mode or "html").strip().lower()
            if m_norm == "copy_link":
                self.copy_text(deep_url)
                return json.dumps({"ok": True, "link": deep_url, "message": "Open-chat link copied!"})
            out_dir = Path.home() / "Downloads"
            out_dir.mkdir(parents=True, exist_ok=True)
            if m_norm == "json":
                dst = out_dir / f"{slug}.jarvischat.json"
                dst.write_text(json.dumps({"ok": True, "format": "jarvis_chat_v1", "thread": th, "messages": msgs}, indent=2), encoding="utf-8")
                self.emit_callback("_desktopToast", f"Exported {dst}")
                return json.dumps({"ok": True, "path": str(dst)})
            if m_norm == "summary":
                lines = [f"JarvisOS Chat — {title}\n"]
                for m in msgs[-10:]:
                    lines.append(f"{'You' if m.get('role') == 'user' else 'Jarvis'}: {str(m.get('content', ''))[:360]}\n")
                lines.append("Download JarvisOS: https://jarvis-app-one-amber.vercel.app")
                self.copy_text("\n".join(lines))
                return json.dumps({"ok": True})
            import html as _html
            cards = []
            for m in msgs:
                is_u = m.get("role") == "user"
                cards.append(f"<div style='padding:12px;border-radius:12px;margin:8px 0;background:{'#1E293B' if is_u else '#0F172A'}'><b>{'User' if is_u else 'JarvisOS'}</b><pre style='white-space:pre-wrap'>{_html.escape(str(m.get('content', '')))}</pre></div>")
            dst = out_dir / f"JarvisOS_{slug}.html"
            dst.write_text(f"<!doctype html><html><body style='background:#070B18;color:#F8FAFC;font-family:sans-serif;padding:18px'><h2>{_html.escape(title)}</h2>{''.join(cards)}</body></html>", encoding="utf-8")
            self.emit_callback("_desktopToast", f"Saved chat HTML: {dst}")
            return json.dumps({"ok": True, "path": str(dst)})
        except Exception as exc:
            return json.dumps({"ok": False, "error": str(exc)})

    def copy_text(self, text: str = "") -> None:
        val = str(text or "")
        if self._on_copy_clipboard:
            try:
                self._on_copy_clipboard(val)
            except Exception:
                pass
        for tool_cmd in (["xclip", "-selection", "clipboard"], ["xsel", "--clipboard", "--input"], ["wl-copy"]):
            if shutil.which(tool_cmd[0]):
                try:
                    subprocess.run(tool_cmd, input=val.encode("utf-8"), timeout=2, check=False)
                    break
                except Exception:
                    pass
        self.emit_callback("_desktopCopy", val)
        self.emit_callback("_desktopToast", "Copied!")

    def start_voice_listen(self) -> None:
        self.emit_callback("onVoiceError", "Desktop Voice Mic uses Web Speech in Chromium or external STT — type directly anytime.")

    def toggle_floating_overlay(self) -> None:
        if self._on_toggle_floating_orb:
            self._on_toggle_floating_orb()
        else:
            self.emit_callback("_desktopToast", "Floating Mini Orb toggled.")

    def _active_sponsor_url(self) -> str:
        custom = self.db.get_setting("sponsor_ad_url", "").strip()
        if custom.startswith("http"):
            return custom
        return SPONSOR_DEFAULT_URLS[int(time.time()) % len(SPONSOR_DEFAULT_URLS)]

    def _ads_status_dict(self) -> dict[str, Any]:
        credits = int(self.db.get_setting("ad_bonus_credits", "0") or 0)
        gaid = self.db.get_setting("desktop_ads_id", "")
        if not gaid:
            gaid = f"linux-{uuid.UUID(int=uuid.getnode())}"
            self.db.set_setting("desktop_ads_id", gaid)
        test_on = self.db.get_setting("ads_test_suite", "0") == "1"
        sponsor_url = self.db.get_setting("sponsor_ad_url", "").strip()
        return {
            "ok": True,
            "provider": "Monetag Clean Sponsor (Linux Desktop)",
            "status": f"Monetag Hybrid Ready • {credits} Pro Boost Credits • Family-Safe",
            "bonusCredits": credits,
            "nativeReady": True,
            "nativeTitle": "Support Free Open JarvisOS Updates",
            "nativeBody": "Open clean sponsor link or claim +1 Pro Boost credit (zero 18+, zero popunder).",
            "nativeAdvertiser": "Monetag Partner",
            "nativeCta": "Open Offer",
            "sponsorUrl": sponsor_url or SPONSOR_DEFAULT_URLS[0],
            "customSponsorUrl": sponsor_url,
            "testSuite": test_on,
            "gaid": gaid,
            "rewardedReady": True,
            "interstitialReady": True,
            "bannerReady": True,
        }

    def get_ads_status_json(self) -> str:
        return json.dumps(self._ads_status_dict(), ensure_ascii=False)

    def watch_rewarded_ad(self) -> None:
        url = self._active_sponsor_url()
        open_url_in_external_browser(url)
        credits = int(self.db.get_setting("ad_bonus_credits", "0") or 0) + 1
        self.db.set_setting("ad_bonus_credits", str(credits))
        self.emit_callback("onRewardedAdEarned", True, credits)
        self.emit_callback("onAdsStatusUpdated", self._ads_status_dict())
        self.emit_callback("_desktopToast", f"+1 Pro Boost Credit Unlocked! ({credits} total)")

    def show_interstitial_ad(self) -> None:
        self.trigger_ad_placement("manual_interstitial")

    def trigger_natural_ad_break(self) -> None:
        self.trigger_ad_placement("coder_turn_complete")

    def trigger_ad_placement(self, placement: str = "") -> None:
        now = time.time()
        last = float(self.db.get_setting("last_desktop_ad_ts", "0") or 0)
        if (now - last) < 120:
            return
        self.db.set_setting("last_desktop_ad_ts", str(now))
        self.emit_callback("onAdsStatusUpdated", self._ads_status_dict())

    def open_sponsor_ad(self, source_tag: str = "jarvisos_card") -> bool:
        return open_url_in_external_browser(self._active_sponsor_url())

    def launch_ad_inspector(self) -> None:
        self.toggle_ads_test_suite()

    def toggle_ads_test_suite(self) -> None:
        cur = self.db.get_setting("ads_test_suite", "0") == "1"
        self.db.set_setting("ads_test_suite", "0" if cur else "1")
        self.emit_callback("onAdsStatusUpdated", self._ads_status_dict())

    def reload_ads(self) -> None:
        self.emit_callback("onAdsStatusUpdated", self._ads_status_dict())
        self.emit_callback("_desktopToast", "Refreshed Monetag Clean Sponsor links.")

    def save_sponsor_ad_url(self, url: str = "") -> None:
        clean = str(url or "").strip()
        self.db.set_setting("sponsor_ad_url", clean)
        self.emit_callback("onAdsStatusUpdated", self._ads_status_dict())
        self.emit_callback("_desktopToast", "Sponsor URL saved!" if clean else "Sponsor URL reset to Monetag default.")

    def copy_ads_gaid(self) -> None:
        gaid = self._ads_status_dict().get("gaid", "")
        if gaid:
            self.copy_text(gaid)

    def is_companion_jarvis_installed(self) -> bool:
        return bool(_find_cli_binary("jarvis-ai") or (Path.home() / ".jarvis-ai").is_dir())

    def open_jarvis_ai_app(self) -> None:
        jb = _find_cli_binary("jarvis-ai")
        if jb:
            subprocess.Popen([jb], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
        else:
            self.emit_callback("_desktopToast", "Companion JARVIS AI is optional on Linux Desktop — all core tools run natively here.")

    # --- Runtime State, Battery Keep-Alive & Local Media Artifacts ---
    def get_runtime_state_json(self) -> str:
        return json.dumps({"generating": False, "active_thread_id": "", "buffered_events": []})

    def is_battery_optimization_ignored(self) -> bool:
        return True

    def request_ignore_battery_optimization(self) -> None:
        self.emit_callback("_desktopToast", "Linux Desktop always runs unrestricted in background.")

    def get_file_content_uri(self, abs_path: str = "") -> str:
        p = str(abs_path or "").strip()
        if not p:
            return ""
        if p.startswith(("http://", "https://", "content://", "/api/media/")):
            return p
        vault_dir = DATA_DIR / "media_vault"
        try:
            rp = Path(os.path.expanduser(p)).resolve()
            if vault_dir.resolve() in rp.parents:
                return f"/api/media/vault/{urllib.parse.quote(rp.name)}"
        except Exception:
            pass
        return f"/api/media/file?path={urllib.parse.quote(p)}"

    def open_media_or_file(self, path_or_uri: str = "") -> None:
        p = str(path_or_uri or "").strip()
        if p:
            open_url_in_external_browser(p if p.startswith("http") else Path(os.path.expanduser(p)).as_uri())

    def share_media_or_file(self, path_or_uri: str = "") -> None:
        self.copy_text(str(path_or_uri or ""))
        self.emit_callback("_desktopToast", f"Path copied: {path_or_uri}")

    def export_artifact_to_downloads(self, src_path: str = "") -> str:
        try:
            src = Path(os.path.expanduser(str(src_path or "").strip()))
            if not src.is_file():
                return json.dumps({"ok": False, "error": "File not found"})
            dl = Path.home() / "Downloads"
            dl.mkdir(parents=True, exist_ok=True)
            dst = dl / src.name
            if dst.resolve() != src.resolve():
                shutil.copy2(src, dst)
            self.emit_callback("_desktopToast", f"Saved to {dst}")
            return json.dumps({"ok": True, "path": str(dst)})
        except Exception as exc:
            return json.dumps({"ok": False, "error": str(exc)})

    def remove_video_watermark_async(self, path_or_url: str = "", company: str = "auto") -> None:
        def _run() -> None:
            try:
                from jarvis_os_core.watermark import remove_video_watermark
                res = remove_video_watermark(path_or_url, out_dir=DATA_DIR / "media_vault", company=company or "auto")
                if res.get("ok") and res.get("video_path"):
                    res["video_uri"] = self.get_file_content_uri(str(res["video_path"]))
                    if res.get("thumb_path"):
                        res["thumb_uri"] = self.get_file_content_uri(str(res["thumb_path"]))
                    self.emit_callback("_desktopToast", "Watermark removed cleanly!" if res.get("cleaned") else "Video saved (no watermark detected).")
                else:
                    self.emit_callback("_desktopToast", "Watermark removal error: " + str(res.get("error") or "failed"))
                self.emit_callback("onWatermarkRemoved", json.dumps(res, ensure_ascii=False))
            except Exception as exc:
                self.emit_callback("_desktopToast", f"Watermark error: {exc}")
                self.emit_callback("onWatermarkRemoved", json.dumps({"ok": False, "error": str(exc)}))
        self._run_bg(_run)

    # --- Instagram GitHub Repo, YouTube & 100-Day Social Scheduler ---
    def get_social_state_json(self) -> str:
        from jarvis_os_core.social_automation import INSTA_REPO_URL
        ig_sec = self.vault.get_platform_secret("instagram")
        ig_u = self.db.get_setting("ig_username_display", ig_sec.get("username", ""))
        ig_ok = self.db.get_setting("ig_connected", "0") == "1" or bool(ig_sec.get("sessionid")) or bool(ig_sec.get("username") and ig_sec.get("password"))
        go = self.vault.get_oauth_token("google_oauth") or {}
        yt_tok = go.get("access_token", "")
        yt_scope = str(go.get("scope") or "")
        yt_ok = bool(yt_tok) and (not yt_scope or "youtube.upload" in yt_scope)
        saved_sites_raw = self.db.get_setting("browser_saved_sites", "[]")
        try:
            saved_domains = {str(s.get("domain") or "").lower() for s in json.loads(saved_sites_raw or "[]")}
        except Exception:
            saved_domains = set()
        yt_brow = any("youtube.com" in d for d in saved_domains)
        ig_brow = any("instagram.com" in d for d in saved_domains) or bool(ig_sec.get("sessionid"))
        fb_tok = (
            (self.vault.get_platform_secret("mcp:facebook_pages_mcp") or {}).get("token")
            or (self.vault.get_platform_secret("mcp:meta_mcp_server") or {}).get("token")
            or (self.vault.get_platform_secret("mcp:meta_official") or {}).get("token")
            or (self.vault.get_platform_secret("mcp:composio_rube") or {}).get("token")
            or ""
        )
        fb_brow = any("facebook.com" in d for d in saved_domains)
        flow_brow = any("labs.google" in d for d in saved_domains)
        upload_providers = [
            {
                "id": "youtube",
                "name": "YouTube Shorts & Videos",
                "oauth_connected": yt_ok,
                "browser_connected": yt_brow,
                "connected": yt_ok or yt_brow,
                "auth_mode": "Google OAuth + Browser" if yt_ok else ("Browser Cookies" if yt_brow else "Sign In Needed"),
                "browser_url": "https://studio.youtube.com/",
            },
            {
                "id": "instagram",
                "name": "Instagram Reels",
                "oauth_connected": ig_ok,
                "browser_connected": ig_brow,
                "connected": ig_ok or ig_brow,
                "username": ig_u,
                "auth_mode": "ID/Pass + Browser" if (ig_ok and ig_brow) else ("ID/Pass + Repo" if ig_ok else ("Browser Cookies" if ig_brow else "Sign In Needed")),
                "browser_url": "https://www.instagram.com/",
            },
            {
                "id": "facebook",
                "name": "Facebook Reels & Pages",
                "oauth_connected": bool(fb_tok),
                "browser_connected": fb_brow,
                "connected": bool(fb_tok) or fb_brow,
                "auth_mode": "Meta Auth + Browser" if fb_tok else ("Browser Cookies" if fb_brow else "Sign In Needed"),
                "browser_url": "https://www.facebook.com/",
            },
            {
                "id": "google_flow",
                "name": "Google Flow (Video Engine)",
                "oauth_connected": bool(self.vault.get_provider_keys("gemini")),
                "browser_connected": flow_brow,
                "connected": flow_brow or bool(self.vault.get_provider_keys("gemini")),
                "auth_mode": "Browser Profile Ready" if flow_brow else "Sign In at labs.google",
                "browser_url": "https://labs.google/fx/tools/flow",
            },
        ]
        return json.dumps({
            "ok": True,
            "insta_repo_installed": self.db.get_setting("insta_repo_installed", "0") == "1",
            "insta_repo_url": INSTA_REPO_URL,
            "ig_connected": ig_ok,
            "ig_username": ig_u,
            "yt_connected": yt_ok,
            "schedule_enabled": self.db.get_setting("social_schedule_enabled", "0") == "1",
            "schedule_time": self.db.get_setting("social_schedule_time", "19:00"),
            "default_platforms": self.db.get_setting("social_default_platforms", "instagram,youtube"),
            "next_alarm": self.db.get_setting("social_next_alarm", ""),
            "upload_providers": upload_providers,
            "stats": self.db.get_social_stats(),
            "queue": self.db.list_social_queue("all", 250),
        }, ensure_ascii=False)

    def install_insta_repo_async(self) -> None:
        def _run() -> None:
            from jarvis_os_core.social_automation import install_insta_repo
            res = install_insta_repo()
            if res.get("ok"):
                self.db.set_setting("insta_repo_installed", "1")
                self.db.set_setting("insta_repo_dir", res.get("repo_dir", ""))
            self.emit_callback("onInstaRepoInstalled", res)
            self.emit_callback("onSocialStateUpdated")
        threading.Thread(target=_run, daemon=True).start()

    def save_instagram_auth_async(self, username: str = "", password: str = "", session_id: str = "", verification_code: str = "") -> None:
        def _run() -> None:
            from jarvis_os_core.social_automation import login_instagram
            u = str(username or "").strip().lstrip("@")
            p = str(password or "").strip()
            s = str(session_id or "").strip()
            vc = str(verification_code or "").strip()
            upd: dict[str, str] = {}
            if u:
                upd["username"] = u
                self.db.set_setting("ig_username_display", u)
            if p:
                upd["password"] = p
            if s:
                upd["sessionid"] = s
            if upd:
                self.vault.set_platform_secret("instagram", upd)
            ig_sec = self.vault.get_platform_secret("instagram")
            res = login_instagram(
                username=u or ig_sec.get("username", ""),
                password=p or ig_sec.get("password", ""),
                sessionid=s or ig_sec.get("sessionid", ""),
                verification_code=vc,
            )
            if res.get("ok"):
                self.db.set_setting("ig_connected", "1")
            self.emit_callback("onIgAuthSaved", res)
            self.emit_callback("onSocialStateUpdated")
        threading.Thread(target=_run, daemon=True).start()

    def generate_video_for_chat_async(self, prompt: str = "", ref_url: str = "", aspect: int = 0, duration_sec: int = 16) -> None:
        def _run() -> None:
            res = self.agent.tools.execute(
                "create_video",
                {"prompt": prompt, "reference_url": ref_url, "aspect": aspect, "duration_sec": duration_sec, "count": 1},
                "manual", "manual", [],
            )
            self.emit_callback("onVideoGeneratedForChat", res)
        threading.Thread(target=_run, daemon=True).start()

    def generate_social_batch_async(
        self, topic: str = "", ref_url: str = "", count: int = 30,
        daily_time: str = "19:00", platforms: str = "instagram,youtube", aspect: int = 0, duration_sec: int = 16,
    ) -> None:
        def _run() -> None:
            from jarvis_os_core.social_automation import build_batch_schedule_items
            items = build_batch_schedule_items(topic, ref_url, int(count or 30), daily_time, platforms, int(aspect or 0), int(duration_sec or 16))
            saved = self.db.enqueue_social_batch(items)
            self.db.set_setting("social_schedule_time", daily_time)
            self.db.set_setting("social_default_platforms", platforms)
            self.db.set_setting("social_schedule_enabled", "1")
            res = {
                "ok": True,
                "scheduled_count": len(saved),
                "first_date": saved[0]["scheduled_date"] if saved else "",
                "last_date": saved[-1]["scheduled_date"] if saved else "",
                "daily_time": daily_time,
                "platforms": platforms,
                "stats": self.db.get_social_stats(),
            }
            self.emit_callback("onSocialBatchReady", res)
            self.emit_callback("onSocialStateUpdated")
        threading.Thread(target=_run, daemon=True).start()

    def trigger_social_upload_now_async(self, post_id: str = "") -> None:
        def _run() -> None:
            res = self.agent.tools.execute("social_campaign", {"op": "post_now", "post_id": post_id}, "manual", "manual", [])
            self.emit_callback("onSocialUploadDone", res)
            self.emit_callback("onSocialStateUpdated")
        threading.Thread(target=_run, daemon=True).start()

    def run_due_social_posts_async(self) -> None:
        def _run() -> None:
            res = self.agent.tools.execute("social_campaign", {"op": "run_due_today", "grace_minutes": 2}, "manual", "manual", [])
            self.emit_callback("onSocialUploadDone", res)
            self.emit_callback("onSocialStateUpdated")
        threading.Thread(target=_run, daemon=True).start()

    def delete_social_post(self, post_id: str = "") -> None:
        self.db.delete_social_post(str(post_id or ""))
        self.emit_callback("onSocialStateUpdated")

    def clear_social_queue(self, filter_status: str = "all") -> None:
        self.db.clear_social_queue(str(filter_status or "all"))
        self.emit_callback("onSocialStateUpdated")

    def save_social_schedule_settings(self, enabled: bool = False, daily_time: str = "19:00", platforms: str = "instagram,youtube") -> None:
        self.db.set_setting("social_schedule_enabled", "1" if enabled else "0")
        if daily_time:
            self.db.set_setting("social_schedule_time", str(daily_time))
        if platforms:
            self.db.set_setting("social_default_platforms", str(platforms))
        self.emit_callback("onSocialStateUpdated")

    def edit_social_post(self, post_id: str = "", fields_json: str = "{}") -> str:
        try:
            fields = json.loads(fields_json or "{}")
            res = self.db.edit_social_post(str(post_id or ""), fields if isinstance(fields, dict) else {})
            self.emit_callback("onSocialStateUpdated")
            return json.dumps(res, ensure_ascii=False)
        except Exception as exc:
            return json.dumps({"ok": False, "error": str(exc)})

    def bulk_update_social_posts(self, filter_status: str = "scheduled", fields_json: str = "{}") -> str:
        try:
            fields = json.loads(fields_json or "{}")
            cnt = self.db.bulk_update_social_posts(str(filter_status or "scheduled"), fields if isinstance(fields, dict) else {})
            self.emit_callback("onSocialStateUpdated")
            return json.dumps({"ok": True, "updated_count": cnt}, ensure_ascii=False)
        except Exception as exc:
            return json.dumps({"ok": False, "error": str(exc)})

    def spread_social_drafts_daily(self, start_date: str = "", daily_time: str = "19:00", platforms: str = "instagram,youtube") -> str:
        cnt = self.db.bulk_spread_social_posts(str(start_date or ""), str(daily_time or "19:00"), str(platforms or "instagram,youtube"))
        if cnt > 0:
            self.db.set_setting("social_schedule_enabled", "1")
        self.emit_callback("onSocialStateUpdated")
        return json.dumps({"ok": True, "spread_count": cnt, "stats": self.db.get_social_stats()}, ensure_ascii=False)

    def regenerate_social_video_async(self, post_id: str = "", prompt_override: str = "", voice_persona: str = "", video_engine: str = "") -> None:
        def _run() -> None:
            res = self.agent.tools.execute(
                "social_campaign",
                {
                    "op": "regenerate_video",
                    "post_id": str(post_id or ""),
                    "topic": str(prompt_override or ""),
                    "voice_persona": str(voice_persona or ""),
                    "video_engine": str(video_engine or ""),
                },
                "manual", "manual", [],
            )
            self.emit_callback("onSocialBatchReady", res)
            self.emit_callback("onSocialStateUpdated")
        threading.Thread(target=_run, daemon=True).start()

    def open_provider_browser_sign_in(self, provider_id: str = "") -> None:
        p = str(provider_id or "").strip().lower()
        urls = {
            "youtube": "https://studio.youtube.com/",
            "instagram": "https://www.instagram.com/accounts/login/",
            "facebook": "https://www.facebook.com/",
            "google_flow": "https://labs.google/fx/tools/flow",
        }
        url = urls.get(p, "https://studio.youtube.com/")
        open_url_in_external_browser(url)
        self.emit_callback("_desktopToast", f"Opened {p or 'provider'} sign-in in browser.")

    def sync_browser_provider_cookies(self, provider_id: str = "") -> str:
        self.emit_callback("onSocialStateUpdated")
        return json.dumps({"ok": True, "provider": str(provider_id or "all")})

    def run_swarm_task_async(self, task: str = "", count: int = 10, roles_json: str = "[]") -> None:
        def _run() -> None:
            try:
                roles = json.loads(roles_json or "[]")
            except Exception:
                roles = []
            res = self.agent.tools._handle_spawn_swarm(
                {"task": str(task or ""), "count": int(count or 10), "roles": roles if isinstance(roles, list) else []},
                self.agent.tools.tasks.get_cwd(),
                progress_cb=lambda ev: self.emit_callback("onSwarmUpdate", ev),
            )
            self.emit_callback("onSwarmDone", res)
        threading.Thread(target=_run, daemon=True).start()

    def talk_swarm_agent_async(self, agent_id: str = "architect", role: str = "", message: str = "") -> None:
        def _run() -> None:
            res = self.agent.tools.talk_swarm_agent(str(agent_id or "architect"), str(role or ""), str(message or ""))
            self.emit_callback("onSwarmAgentReply", res)
        threading.Thread(target=_run, daemon=True).start()

    def _social_scheduler_loop(self) -> None:
        while not self._social_stop.wait(45):
            try:
                if self.db.get_setting("social_schedule_enabled", "0") != "1":
                    continue
                res = self.agent.tools.execute("social_campaign", {"op": "run_due_today", "grace_minutes": 2}, "sched", "sched", [])
                if (res or {}).get("processed", 0) > 0:
                    self.emit_callback("onSocialStateUpdated")
            except Exception:
                pass

    def shutdown(self) -> None:
        from jarvis_os_core.oauth import stop_active_google_oauth_server
        self._social_stop.set()
        stop_active_google_oauth_server()
        for sid in list(self._pty_threads):
            self._pty_threads[sid] = False
        self.pty_mgr.close_all()


class _ReusableThreadingHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    allow_reuse_address = True
    daemon_threads = True


def start_desktop_bridge_server(
    bridge: JarvisDesktopBridge,
    host: str = "127.0.0.1",
    port: int = 0,
) -> tuple[_ReusableThreadingHTTPServer, int]:
    """Start the local desktop UI + Bridge HTTP/SSE server and return `(server, bound_port)`."""
    ui_path = find_ui_html_path()
    shim_path = Path(__file__).with_name("desktop_bridge.js")

    raw_html = ui_path.read_text(encoding="utf-8")
    injected_html = raw_html.replace(
        "<head>",
        "<head>\n<script src=\"/desktop-bridge.js\"></script>",
        1,
    ) if "<head>" in raw_html else ("<script src=\"/desktop-bridge.js\"></script>\n" + raw_html)
    html_bytes = injected_html.encode("utf-8")
    shim_bytes = shim_path.read_bytes()

    class Handler(http.server.BaseHTTPRequestHandler):
        def _send_bytes(self, code: int, ctype: str, data: bytes) -> None:
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(data)

        def _send_json(self, code: int, obj: Any) -> None:
            self._send_bytes(code, "application/json; charset=utf-8", json.dumps(obj, ensure_ascii=False).encode("utf-8"))

        def _send_media_range(self, fp: Path, send_body: bool = True) -> None:
            if not fp.is_file():
                self._send_json(404, {"ok": False, "error": "Media file not found"})
                return
            size = fp.stat().st_size
            ctype = mimetypes.guess_type(str(fp))[0] or ("video/mp4" if fp.suffix.lower() in (".mp4", ".mov", ".m4v") else "application/octet-stream")
            rng = str(self.headers.get("Range") or "").strip()
            start, end, status = 0, max(0, size - 1), 200
            if rng.lower().startswith("bytes=") and size > 0:
                spec = rng.split("=", 1)[1].split(",", 1)[0].strip()
                p_s, _, p_e = spec.partition("-")
                try:
                    if p_s and p_e:
                        start, end = int(p_s), int(p_e)
                    elif p_s:
                        start, end = int(p_s), size - 1
                    elif p_e:
                        start, end = max(0, size - int(p_e)), size - 1
                    start = max(0, min(start, size - 1))
                    end = max(start, min(end, size - 1))
                    status = 206
                except Exception:
                    start, end, status = 0, max(0, size - 1), 200
            clen = (end - start + 1) if size > 0 else 0
            self.send_response(status)
            self.send_header("Content-Type", ctype)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Cache-Control", "no-store")
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.send_header("Content-Length", str(clen))
            self.end_headers()
            if not send_body or clen == 0:
                return
            with fp.open("rb") as f:
                f.seek(start)
                rem = clen
                while rem > 0:
                    chunk = f.read(min(65536, rem))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    rem -= len(chunk)

        def do_HEAD(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            if path.startswith("/api/media/vault/"):
                fname = Path(urllib.parse.unquote(path[len("/api/media/vault/"):])).name
                self._send_media_range(DATA_DIR / "media_vault" / fname, send_body=False)
                return
            if path == "/api/media/file":
                qs = urllib.parse.parse_qs(parsed.query)
                raw_p = (qs.get("path") or [""])[0]
                if raw_p:
                    self._send_media_range(Path(os.path.expanduser(raw_p)), send_body=False)
                    return
            self._send_json(404, {"ok": False, "error": "Not found"})

        def do_GET(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            if path in ("/", "/index.html"):
                self._send_bytes(200, "text/html; charset=utf-8", html_bytes)
                return
            if path == "/desktop-bridge.js":
                self._send_bytes(200, "application/javascript; charset=utf-8", shim_bytes)
                return
            if path == "/api/health":
                self._send_json(200, {"ok": True, "app": "JarvisOS-Desktop", "version": __version__})
                return
            if path.startswith("/api/media/vault/"):
                fname = Path(urllib.parse.unquote(path[len("/api/media/vault/"):])).name
                self._send_media_range(DATA_DIR / "media_vault" / fname, send_body=True)
                return
            if path == "/api/media/file":
                qs = urllib.parse.parse_qs(parsed.query)
                raw_p = (qs.get("path") or [""])[0]
                if raw_p:
                    self._send_media_range(Path(os.path.expanduser(raw_p)), send_body=True)
                    return
                self._send_json(404, {"ok": False, "error": "File not found"})
                return
            if path == "/api/desktop/events":
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-cache")
                self.send_header("Connection", "keep-alive")
                self.end_headers()
                q = bridge.register_sse_client()
                try:
                    self.wfile.write(b": connected\n\n")
                    self.wfile.flush()
                    while True:
                        try:
                            chunk = q.get(timeout=15)
                            self.wfile.write(chunk.encode("utf-8"))
                            self.wfile.flush()
                        except queue.Empty:
                            self.wfile.write(b": ping\n\n")
                            self.wfile.flush()
                except Exception:
                    pass
                finally:
                    bridge.unregister_sse_client(q)
                return
            self._send_json(404, {"ok": False, "error": "Not found"})

        def do_POST(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            try:
                length = int(self.headers.get("Content-Length", "0") or 0)
                raw_body = self.rfile.read(length).decode("utf-8") if length > 0 else "{}"
                body = json.loads(raw_body or "{}")
            except Exception as exc:
                self._send_json(400, {"ok": False, "error": f"Invalid JSON: {exc}"})
                return

            if path == "/api/bridge":
                method = str(body.get("method") or "")
                args = body.get("args") or []
                try:
                    res = bridge.dispatch(method, list(args) if isinstance(args, list) else [])
                    self._send_json(200, {"ok": True, "result": res})
                except KeyError as exc:
                    self._send_json(404, {"ok": False, "error": str(exc)})
                except Exception as exc:
                    self._send_json(500, {"ok": False, "error": str(exc)})
                return

            if path == "/api/desktop/upload-attachment":
                att = bridge.upload_dropped_attachment(
                    name=str(body.get("name") or "file"),
                    kind=str(body.get("kind") or "file"),
                    size=int(body.get("size") or 0),
                    b64=str(body.get("base64") or ""),
                )
                self._send_json(200, att)
                return

            self._send_json(404, {"ok": False, "error": f"Unknown endpoint: {path}"})

        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

    server = _ReusableThreadingHTTPServer((host, port), Handler)
    bound_port = int(server.server_address[1])
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, bound_port
