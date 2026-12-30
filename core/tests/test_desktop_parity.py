"""100% Parity & Loopback Integration Tests for JarvisOS Linux Desktop (.deb) Host."""

from __future__ import annotations

import json
import re
import sys
import tempfile
import threading
import unittest
import urllib.request
from pathlib import Path
from unittest.mock import patch

ROOT_DIR = Path(__file__).resolve().parents[2]
CORE_ROOT = ROOT_DIR / "core"
GUI_ROOT = ROOT_DIR / "linux-deb"
sys.path.insert(0, str(CORE_ROOT))
sys.path.insert(0, str(GUI_ROOT))

from jarvis_os_core.agent import JarvisAgent
from jarvis_os_core.db import JarvisDatabase
from jarvis_os_core.vault import SecretVault
from jarvis_os_gui.desktop_bridge import JarvisDesktopBridge, find_ui_html_path, start_desktop_bridge_server


class TestDesktopParity(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        tmp_path = Path(self._tmp.name)
        self.db = JarvisDatabase(tmp_path / "jarvis_test.db")
        self.vault = SecretVault(tmp_path / "vault_test.json")
        self.agent = JarvisAgent(db=self.db, vault=self.vault)
        self.bridge = JarvisDesktopBridge(agent=self.agent)

    def tearDown(self) -> None:
        self.bridge.shutdown()
        self._tmp.cleanup()

    def _call(self, port: int, method: str, args: list | None = None):
        req = urllib.request.Request(
            f"http://127.0.0.1:{port}/api/bridge",
            data=json.dumps({"method": method, "args": args or []}).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=10) as resp:
            return json.loads(resp.read().decode("utf-8"))

    def test_every_ui_callbridge_method_exists(self) -> None:
        ui_html = (ROOT_DIR / "android-app" / "assets" / "ui" / "index.html").read_text(encoding="utf-8")
        ui_methods = sorted(set(re.findall(r'callBridge\(\s*["\']([a-zA-Z0-9_]+)["\']', ui_html)))
        self.assertGreaterEqual(len(ui_methods), 95)
        missing = [m for m in ui_methods if not self.bridge.has_method(m)]
        self.assertEqual(missing, [], f"Missing bridge methods in JarvisDesktopBridge: {missing}")

        shim_js = (GUI_ROOT / "jarvis_os_gui" / "desktop_bridge.js").read_text(encoding="utf-8")
        shim_names = set(re.findall(r'"([a-zA-Z0-9_]+)"', shim_js))
        missing_in_shim = [m for m in ui_methods if m not in shim_names]
        self.assertEqual(missing_in_shim, [], f"Missing methods in desktop_bridge.js: {missing_in_shim}")

    def test_external_auth_always_uses_external_browser(self) -> None:
        opened: list[str] = []
        with patch("jarvis_os_gui.desktop_bridge.open_url_in_external_browser", side_effect=lambda u: opened.append(u) or True), \
             patch("jarvis_os_gui.desktop_bridge.wait_google_pkce_callback", return_value={"ok": True, "email": "test@example.com"}):
            self.bridge.dispatch("openExternalAuthUrl", ["https://accounts.google.com/o/oauth2/v2/auth", "google_oauth"])
            self.bridge.dispatch("openOAuthUrl", ["https://github.com/login/device"])
            self.bridge.dispatch("openInExternalBrowser", ["https://vercel.com"])
            res = json.loads(self.bridge.dispatch("startGooglePkceExternalAuth", ["test-client-id.apps.googleusercontent.com"]))
            threading.Event().wait(0.05)
        self.assertTrue(res["ok"])
        self.assertEqual(len(opened), 4)
        self.assertTrue(any("accounts.google.com" in u for u in opened))

    def test_loopback_http_sse_pty_and_full_bridge_roundtrip(self) -> None:
        server, port = start_desktop_bridge_server(self.bridge, host="127.0.0.1", port=0)
        try:
            # 1. Exact UI + injected bridge shim
            html = urllib.request.urlopen(f"http://127.0.0.1:{port}/", timeout=5).read().decode("utf-8")
            self.assertIn('<script src="/desktop-bridge.js"></script>', html)
            self.assertIn('id="starBg"', html)
            js_shim = urllib.request.urlopen(f"http://127.0.0.1:{port}/desktop-bridge.js", timeout=5).read().decode("utf-8")
            self.assertIn("window.JarvisBridge", js_shim)
            self.assertEqual(find_ui_html_path().resolve(), (ROOT_DIR / "android-app" / "assets" / "ui" / "index.html").resolve())

            # 2. SSE live listener thread (for onRewardedAdEarned, onTerminalStream, etc.)
            sse_events: list[dict] = []
            sse_stop = threading.Event()

            def _sse_reader() -> None:
                try:
                    with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/desktop/events", timeout=8) as stream:
                        while not sse_stop.is_set():
                            line = stream.readline().decode("utf-8", errors="replace")
                            if not line:
                                break
                            if line.startswith("data: "):
                                sse_events.append(json.loads(line[6:].strip()))
                except Exception:
                    pass

            t_sse = threading.Thread(target=_sse_reader, daemon=True)
            t_sse.start()

            # 3. Bootstrap parity
            boot = json.loads(self._call(port, "bootstrap")["result"])
            self.assertTrue(boot["ok"])
            self.assertGreaterEqual(boot["catalog_stats"]["providers"], 300)
            self.assertGreaterEqual(boot["catalog_stats"]["models"], 10000)
            self.assertTrue(boot["all_files_granted"])
            self.assertTrue(boot["permissions"]["overlay_granted"])
            self.assertGreaterEqual(len(boot["agents"]), 6)

            # 4. Threads, Fork & Persistent Queue (enqueue, promote, pop, clear)
            th = json.loads(self._call(port, "createThread", ["Parity Test", "jarvis-os"])["result"])
            tid = th["id"]
            self._call(port, "enqueueMessage", [tid, "first job", "[]"])
            q2 = json.loads(self._call(port, "enqueueMessage", [tid, "urgent job", "[]"])["result"])
            promoted = json.loads(self._call(port, "promoteQueued", [tid, q2["id"]])["result"])
            self.assertEqual(promoted[0]["prompt"], "urgent job")
            popped = json.loads(self._call(port, "popNextQueued", [tid])["result"])
            self.assertEqual(popped["prompt"], "urgent job")
            forked = json.loads(self._call(port, "forkThread", [tid])["result"])
            self.assertIn("(Fork)", forked["title"])

            # 5. Catalog search, Provider models, Skills, Slash Commands, Memory, Notes, MCP
            cat = json.loads(self._call(port, "searchCatalog", ["groq", 20])["result"])
            self.assertTrue(any(p["id"] == "groq" for p in cat["providers"]))
            self._call(port, "saveProviderKeys", ["groq", "gsk_test_key_123456"])
            pmod = json.loads(self._call(port, "getProviderModels", ["groq"])["result"])
            self.assertTrue(pmod["provider"]["connected"])

            self._call(port, "saveSkill", ["TestSkill", "Desc", "Run clean"])
            self._call(port, "saveSlashCommand", ["/fast", "Fast Mode", "Do quickly: "])
            self._call(port, "saveSlashCommand", ["/tempcmd", "Temp", "Del"])
            sc_after = json.loads(self._call(port, "deleteSlashCommand", ["/tempcmd"])["result"])
            self.assertFalse(any(x["cmd"] == "/tempcmd" for x in sc_after))

            mems = json.loads(self._call(port, "saveMemory", ["Rule 1", "Always respond concisely"])["result"])
            self.assertEqual(len(mems), 1)
            self._call(port, "saveNote", ["Idea", "Linux Starry Night works cleanly"])

            # 6. Files, Terminal command & real interactive PTY via SSE
            tmp_file = Path(self._tmp.name) / "hello.txt"
            self._call(port, "saveFileText", [str(tmp_file), "hello linux deb"])
            rf = json.loads(self._call(port, "readFileText", [str(tmp_file)])["result"])
            self.assertIn("hello linux deb", rf.get("content", ""))

            cmd_out = json.loads(self._call(port, "runTerminalCmd", ["echo LINUX_DEB_OK"])["result"])
            self.assertIn("LINUX_DEB_OK", cmd_out.get("stdout", ""))

            self._call(port, "startPtySessionAsync", ["auto", 24, 80])
            pty_sid = ""
            for _ in range(40):
                started = [e for e in sse_events if e.get("fn") == "onTerminalSessionStarted"]
                if started:
                    pty_sid = started[-1]["args"][0].get("session_id", "")
                    break
                threading.Event().wait(0.05)
            self.assertTrue(pty_sid)
            self._call(port, "sendPtyInput", [pty_sid, "echo PTY_ECHO_99\n"])
            streamed = ""
            for _ in range(40):
                streamed = "".join(e["args"][1] for e in sse_events if e.get("fn") == "onTerminalStream")
                if "PTY_ECHO_99" in streamed:
                    break
                threading.Event().wait(0.05)
            self.assertIn("PTY_ECHO_99", streamed)
            self._call(port, "closePtySession", [pty_sid])

            # 7. Hybrid Monetag Sponsor + Rewarded Boost Credits via SSE
            with patch("jarvis_os_gui.desktop_bridge.open_url_in_external_browser", return_value=True):
                self._call(port, "watchRewardedAd")
            for _ in range(20):
                if any(e.get("fn") == "onRewardedAdEarned" for e in sse_events):
                    break
                threading.Event().wait(0.05)
            earned = [e for e in sse_events if e.get("fn") == "onRewardedAdEarned"]
            self.assertTrue(earned and earned[-1]["args"] == [True, 1])

            sse_stop.set()
        finally:
            server.shutdown()
            server.server_close()

    def test_100_video_daily_scheduler_and_social_state(self) -> None:
        from jarvis_os_core.social_automation import build_batch_schedule_items

        items = build_batch_schedule_items(
            topic="Viral Coding Reels",
            reference_url="https://www.instagram.com/reel/example123/",
            count=100,
            daily_time="19:30",
            platforms="instagram,youtube",
        )
        self.assertEqual(len(items), 100)
        dates = [it["scheduled_date"] for it in items]
        self.assertEqual(len(set(dates)), 100)

        saved = self.db.enqueue_social_batch(items)
        self.assertEqual(len(saved), 100)
        stats = self.db.get_social_stats()
        self.assertEqual(stats["total"], 100)
        self.assertEqual(stats["pending"], 100)

        state = json.loads(self.bridge.get_social_state_json())
        self.assertTrue(state["ok"])
        self.assertEqual(len(state["queue"]), 100)

        rt = json.loads(self.bridge.get_runtime_state_json())
        self.assertIn("generating", rt)

    def test_agy_effort_omit_for_tiered_model_and_instagram_ua(self) -> None:
        from jarvis_os_core.agy_runner import AgyManager
        from jarvis_os_core.tools import smart_fetch_url

        mgr = AgyManager()
        captured_cmd: list[str] = []

        def _fake_worker(jid: str, cmd: list[str], cwd: str) -> None:
            captured_cmd.extend(cmd)

        with patch("jarvis_os_core.agy_runner.find_agy_binary", return_value="/usr/local/bin/agy"), \
             patch.object(mgr, "is_signed_in", return_value=True), \
             patch.object(mgr, "_run_job_worker", side_effect=_fake_worker):
            res = mgr.start_job("hello", model="gemini-4-hydrogen-xhigh", effort="medium")
        self.assertTrue(res["ok"])
        self.assertNotIn("--effort", captured_cmd)

        seen_headers: list[dict] = []

        class _FakeResp:
            def __init__(self) -> None:
                self.headers = {"Content-Type": "text/html"}
            def read(self) -> bytes:
                return b'<html><meta property="og:title" content="Test Reel Title"><meta property="og:description" content="Desc here"></html>'
            def geturl(self) -> str:
                return "https://www.instagram.com/reel/DhHqzTHN7G6/"
            def __enter__(self):
                return self
            def __exit__(self, *a):
                return False

        def _fake_urlopen(req, timeout=10):
            seen_headers.append(dict(req.header_items()))
            return _FakeResp()

        with patch("jarvis_os_core.tools.urllib.request.urlopen", side_effect=_fake_urlopen):
            fetched = smart_fetch_url("https://www.instagram.com/reel/DhHqzTHN7G6/")
        self.assertEqual(fetched["title"], "Test Reel Title")
        self.assertTrue(any("facebookexternalhit" in str(v).lower() for h in seen_headers for v in h.values()))

    def test_jarvis_ai_mcp_catalog_google_scopes_and_vault_sync(self) -> None:
        from jarvis_os_core.brain_sync import collect_local_device_bundle
        from jarvis_os_core.oauth import build_google_pkce_auth_url, prepare_mcp_oauth_pkce

        mcps = {m["id"]: m for m in self.db.list_mcp_servers()}
        for req_id in ("context7", "exa", "deepwiki", "notion", "linear", "stripe", "vercel", "huggingface", "stitch", "google_drive"):
            self.assertIn(req_id, mcps)
        self.assertGreaterEqual(len(mcps), 42)

        basic = build_google_pkce_auth_url("113060634580-test.apps.googleusercontent.com", scope_mode="basic")
        self.assertIn("127.0.0.1%3A48123%2Foauth2callback", basic["auth_url"])
        self.assertNotIn("youtube.upload", basic["auth_url"])

        import io
        import urllib.error
        def _mock_urlopen(req, timeout=6):
            url = getattr(req, "full_url", "")
            class _R:
                def __init__(self, body: bytes, status: int = 200) -> None:
                    self._b = body
                    self.status = status
                    self.headers = {}
                def read(self) -> bytes:
                    return self._b
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
            if url.endswith("/mcp") and req.get_method() == "POST":
                raise urllib.error.HTTPError(url, 401, "Unauthorized", {}, io.BytesIO(b""))
            if "oauth-protected-resource" in url:
                return _R(json.dumps({"authorization_servers": ["https://auth.example.com"], "resource": url}).encode("utf-8"))
            if "oauth-authorization-server" in url:
                return _R(json.dumps({
                    "authorization_endpoint": "https://auth.example.com/authorize",
                    "token_endpoint": "https://auth.example.com/token",
                    "registration_endpoint": "https://auth.example.com/register",
                }).encode("utf-8"))
            if url == "https://auth.example.com/register":
                return _R(json.dumps({"client_id": "dyn_client_123"}).encode("utf-8"))
            raise urllib.error.HTTPError(url, 404, "Not Found", {}, io.BytesIO(b""))

        with patch("urllib.request.urlopen", side_effect=_mock_urlopen):
            prep = prepare_mcp_oauth_pkce("notion", "https://mcp.notion.com/mcp")
        self.assertEqual(prep["mode"], "browser_oauth")
        self.assertIn("dyn_client_123", prep["auth_url"])

        self.vault.set_provider_keys("groq", ["gsk_unit_test_abc"])
        bundle = collect_local_device_bundle(db=self.db, vault=self.vault)
        self.assertTrue(bundle["ok"])
        self.assertIn("gsk_unit_test_abc", bundle["provider_keys"].get("groq", []))

        # Verify companion sync & bridge client parity methods work safely
        comp_res = json.loads(self.bridge.dispatch("syncGoogleFromCompanion", []))
        self.assertTrue(comp_res["ok"])
        with patch("jarvis_os_gui.desktop_bridge.open_url_in_external_browser", return_value=True), \
             patch("jarvis_os_gui.desktop_bridge.wait_google_pkce_callback", return_value={"ok": True, "email": "test@example.com"}):
            relay_res = json.loads(self.bridge.dispatch("startJarvisAiGoogleSignIn", ["youtube"]))
            self.assertTrue(relay_res["ok"])
            self.assertEqual(relay_res["mode"], "loopback_pkce")
            threading.Event().wait(0.05)

        # Verify /api/integrations/google + collect_local_device_bundle_standalone in Termux Bridge
        import importlib.util
        spec = importlib.util.spec_from_file_location(
            "jarvis_bridge_mod",
            str(ROOT_DIR / "android-app" / "assets" / "bridge" / "jarvis_bridge.py"),
        )
        assert spec and spec.loader
        jb = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(jb)
        jb_bundle = jb.collect_local_device_bundle_standalone()
        self.assertTrue(jb_bundle["ok"])
        self.assertIn("oauth_tokens", jb_bundle)

        cat = json.loads(self.bridge.dispatch("searchCatalog", ["", 160]))
        self.assertGreaterEqual(int(cat.get("total_providers", 0)), 350)
        bsrc = (ROOT_DIR / "android-app" / "assets" / "bridge" / "jarvis_bridge.py").read_text(encoding="utf-8")
        self.assertIn("jarvis_ffmpeg_video", bsrc)
        self.assertIn("jarvis_spawn_swarm", bsrc)
        self.assertTrue(self.bridge.has_method("runSwarmTaskAsync"))
        self.assertTrue(self.bridge.has_method("talkSwarmAgentAsync"))


if __name__ == "__main__":
    unittest.main()
