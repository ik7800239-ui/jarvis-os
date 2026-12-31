"""Automated tests for JarvisOS Shared Core: DB, Zero-Amnesia Switch, Auto-Switch, Checkpoints & Tools."""

from __future__ import annotations

import http.server
import json
import os
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

CORE_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CORE_ROOT))

from jarvis_os_core.agent import JarvisAgent
from jarvis_os_core.config import BUILTIN_AGENTS, BUILTIN_MCP_PACKS
from jarvis_os_core.db import JarvisDatabase
from jarvis_os_core.providers import fit_context_window
from jarvis_os_core.server import create_server
from jarvis_os_core.vault import SecretVault


class _MockOpenAIState:
    calls: list[dict] = []
    mode: str = "ok"


def _start_mock_provider_server():
    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):  # noqa: N802
            body = json.dumps({"data": [{"id": "mock-coder-32b", "context_length": 32768}]}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_POST(self):  # noqa: N802
            length = int(self.headers.get("Content-Length", "0") or 0)
            payload = json.loads(self.rfile.read(length).decode("utf-8"))
            _MockOpenAIState.calls.append({"path": self.path, "payload": payload})
            if self.path.startswith("/limit"):
                err = json.dumps({"error": {"message": "Rate limit reached"}}).encode("utf-8")
                self.send_response(429)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(err)))
                self.end_headers()
                self.wfile.write(err)
                return

            if payload.get("model") == "missing-model":
                err = json.dumps({"error": {"message": "model_not_found: missing-model does not exist"}}).encode("utf-8")
                self.send_response(404)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(err)))
                self.end_headers()
                self.wfile.write(err)
                return

            msgs = payload.get("messages", [])
            last_user = next((m.get("content", "") for m in reversed(msgs) if m.get("role") == "user"), "")
            if _MockOpenAIState.mode == "tool_once" and len(_MockOpenAIState.calls) == 1:
                reply = {
                    "choices": [{
                        "message": {
                            "role": "assistant",
                            "content": "",
                            "tool_calls": [{
                                "id": "call_1",
                                "type": "function",
                                "function": {
                                    "name": "write_file",
                                    "arguments": json.dumps({"path": _MockOpenAIState.target_file, "content": "UPDATED_BY_AGENT\n"}),
                                },
                            }],
                        }
                    }],
                    "usage": {"prompt_tokens": 50, "completion_tokens": 20},
                }
            else:
                has_remembered = any("ISRAIL_SECRET_CODE_99" in str(m.get("content", "")) for m in msgs)
                reply = {
                    "choices": [{
                        "message": {
                            "role": "assistant",
                            "content": f"remembered={has_remembered} reply_to={last_user}",
                        }
                    }],
                    "usage": {"prompt_tokens": 60, "completion_tokens": 12},
                }
            raw = json.dumps(reply).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def log_message(self, format, *args):  # noqa: A002
            return

    srv = http.server.HTTPServer(("127.0.0.1", 0), Handler)
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    return srv


class JarvisCoreTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.db = JarvisDatabase(root / "test.db")
        self.vault = SecretVault(root / "vault.json")
        self.agent = JarvisAgent(db=self.db, vault=self.vault)
        self.agent.agy.profiles_dir = root / "agy_profiles"
        self.agent.agy.accounts_file = self.agent.agy.profiles_dir / "accounts.json"
        self.agent.agy.token_file = root / "no_host_token.json"
        self.agent.agy.antigem_accts_dir = root / "no_host_accts"
        self.agent.agy._cache = {"fetched_at": 0.0, "email": "", "version": "", "models": [], "usage": {}}

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_zero_amnesia_provider_switch_and_429_failover(self) -> None:
        srv = _start_mock_provider_server()
        try:
            port = srv.server_address[1]
            # Primary provider returns 429; Backup custom provider succeeds and sees full prior turn
            p_limit = self.db.add_custom_provider(
                name="PrimaryLimit", base_url=f"http://127.0.0.1:{port}/limit", protocol="openai", default_model="limit-model", provider_id="custom_limit"
            )
            p_ok = self.db.add_custom_provider(
                name="BackupFast", base_url=f"http://127.0.0.1:{port}/ok", protocol="openai", default_model="backup-model", provider_id="custom_ok"
            )
            self.vault.add_provider_key(p_limit["id"], "sk-limit-123")
            self.vault.add_provider_key(p_ok["id"], "sk-ok-456")

            _MockOpenAIState.calls.clear()
            _MockOpenAIState.mode = "ok"
            probe = self.agent.client.test_connection(p_ok["id"])
            self.assertTrue(probe["ok"])
            self.assertEqual(probe["models_count"], 1)

            th = self.db.create_thread(title="Switch Test", provider=p_ok["id"], model="backup-model")
            turn1 = self.agent.run_turn(th["id"], "Remember this token: ISRAIL_SECRET_CODE_99")
            self.assertIn("remembered=True", turn1["content"])

            # Now switch thread onto hitting-429 provider -> must auto-failover back to healthy provider & STILL remember!
            self.db.switch_thread_model(th["id"], p_limit["id"], "limit-model")
            turn2 = self.agent.run_turn(th["id"], "Continue from where we stopped")
            self.assertTrue(turn2["auto_switched"])
            self.assertEqual(turn2["provider_id"], p_ok["id"])
            self.assertIn("remembered=True", turn2["content"])
        finally:
            srv.shutdown()
            srv.server_close()

    def test_auto_mode_cascade_and_dead_model_auto_prune(self) -> None:
        srv = _start_mock_provider_server()
        try:
            port = srv.server_address[1]
            # Provider 1 uses /limit (always 429); Provider 2 uses /ok but starts with a dead 404 model then working model
            p1 = self.db.add_custom_provider(
                name="ProvA", base_url=f"http://127.0.0.1:{port}/limit", protocol="openai", default_model="dead-a", provider_id="custom_a"
            )
            p2 = self.db.add_custom_provider(
                name="ProvB", base_url=f"http://127.0.0.1:{port}/ok", protocol="openai", default_model="working-b", provider_id="custom_b"
            )
            self.db.update_provider_models_status(p2["id"], models=[
                {"id": "missing-model", "name": "missing-model", "context": 32768, "tier": "pro"},
                {"id": "working-b", "name": "working-b", "context": 32768, "tier": "fast"},
            ])
            self.vault.add_provider_key(p1["id"], "sk-a")
            self.vault.add_provider_key(p2["id"], "sk-b")

            _MockOpenAIState.calls.clear()
            _MockOpenAIState.mode = "ok"
            th = self.db.create_thread(title="Auto Cascade", provider="auto", model="auto")
            turn = self.agent.run_turn(th["id"], "Auto pick the working provider cleanly")
            self.assertEqual(turn["provider_id"], p2["id"])
            self.assertEqual(turn["model_id"], "working-b")
            # Runtime HTTP 404 inside invoke_with_failover must have auto-pruned missing-model
            rem = [m["id"] for m in self.db.get_provider(p2["id"])["models"]]
            self.assertNotIn("missing-model", rem)
            self.assertIn("working-b", rem)
        finally:
            srv.shutdown()
            srv.server_close()

    def test_pre_edit_file_checkpoint_and_restore(self) -> None:
        srv = _start_mock_provider_server()
        try:
            port = srv.server_address[1]
            p_ok = self.db.add_custom_provider(
                name="ToolProvider", base_url=f"http://127.0.0.1:{port}/ok", protocol="openai", default_model="m1", provider_id="custom_tool"
            )
            self.vault.add_provider_key(p_ok["id"], "sk-tool-123")
            target = Path(self.tmp.name) / "demo.txt"
            target.write_text("ORIGINAL_STATE\n", encoding="utf-8")

            _MockOpenAIState.calls.clear()
            _MockOpenAIState.mode = "tool_once"
            _MockOpenAIState.target_file = str(target)

            th = self.db.create_thread(provider=p_ok["id"], model="m1")
            turn = self.agent.run_turn(th["id"], "Update demo.txt")
            self.assertEqual(target.read_text(encoding="utf-8"), "UPDATED_BY_AGENT\n")
            self.assertIn(str(target), turn["edited_files"])

            restored = self.db.restore_file_checkpoint(th["id"], turn["id"])
            self.assertIn(str(target), restored)
            self.assertEqual(target.read_text(encoding="utf-8"), "ORIGINAL_STATE\n")
        finally:
            srv.shutdown()
            srv.server_close()

    def test_token_diet_context_compression_preserves_checkpoint(self) -> None:
        huge_history = [
            {"role": "user", "content": f"step {i} " + ("X" * 3000), "tool_calls": [], "tool_results": []}
            for i in range(25)
        ]
        cp = {"goal": "Build JarvisOS", "completed_steps": ["db_init"], "modified_files": ["db.py"], "pending_step": "Build APK"}
        fitted = fit_context_window(huge_history, "sys", max_context_tokens=16000, rolling_digest="Started repo", checkpoint=cp, token_diet=True)
        joined = "\n".join(m["content"] for m in fitted)
        self.assertIn("Build JarvisOS", joined)
        self.assertIn("Build APK", joined)
        self.assertLess(len(fitted), len(huge_history))

    def test_browser_controller_and_local_server(self) -> None:
        srv_b = self.agent.tools.browser
        srv_b._parse_dom(
            '<html><title>Test Site</title><body><form><input name="email" placeholder="Email"/><button id="go">Submit</button></form></body></html>',
            "https://example.com",
        )
        snap = srv_b.snapshot()
        self.assertEqual(snap["title"], "Test Site")
        self.assertGreaterEqual(len(snap["interactive_elements"]), 2)
        typed = srv_b.action("type", ref="email", text="israil@example.com")
        self.assertTrue(typed["ok"])

        api_srv = create_server(port=0, db=self.db, vault=self.vault)
        port = api_srv.server_address[1]
        t = threading.Thread(target=api_srv.serve_forever, daemon=True)
        t.start()
        try:
            import urllib.request
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/health", timeout=5) as r:
                d = json.loads(r.read().decode("utf-8"))
                self.assertTrue(d["ok"])
                self.assertEqual(d["app"], "JarvisOS")
            fetched = self.agent.tools.execute("fetch_url", {"url": f"http://127.0.0.1:{port}/api/health", "raw": True}, "t0", "m0", [])
            self.assertTrue(fetched["ok"])
            self.assertIn("JarvisOS", fetched["content"])
        finally:
            api_srv.shutdown()
            api_srv.server_close()

    def test_agent_modes_aider_antigravity_and_command_tool(self) -> None:
        self.db.set_setting("active_agent", "aider")
        th = self.db.create_thread(title="Aider Mode", provider="auto", model="auto")
        sp = self.agent._build_system_prompt(th)
        self.assertIn("Aider Coding Agent", sp)
        self.db.set_setting("active_agent", "antigravity")
        sp2 = self.agent._build_system_prompt(th)
        self.assertIn("Antigravity Agent", sp2)

        sub = Path(self.tmp.name) / "sub_ws"
        sub.mkdir()
        r1 = self.agent.tools.execute("run_command", {"command": f"cd {sub} && echo JARVIS_CMD_OK"}, th["id"], "m1", [])
        self.assertTrue(r1["ok"])
        self.assertIn("JARVIS_CMD_OK", r1["stdout"])
        # Verify persistent cwd carried over to next command
        r2 = self.agent.tools.execute("run_command", {"command": "pwd"}, th["id"], "m1", [])
        self.assertTrue(r2["ok"])
        self.assertEqual(Path(r2["stdout"].strip()).resolve(), sub.resolve())

        # Verify background daemon + manage_task cleanly without unclosed pipes
        bg = self.agent.tools.execute("run_command", {"command": "echo BG_DONE", "background": True}, th["id"], "m1", [])
        self.assertTrue(bg["ok"])
        self.assertTrue(bg["background"])
        st = {}
        for _ in range(30):
            st = self.agent.tools.execute("manage_task", {"action": "status", "task_id": bg["task_id"]}, th["id"], "m1", [])
            if st.get("done"):
                break
            time.sleep(0.05)
        self.assertTrue(st.get("done"))
        self.assertIn("BG_DONE", st.get("output", ""))
        self.agent.tools.execute("manage_task", {"action": "kill", "task_id": bg["task_id"]}, th["id"], "m1", [])

    def test_multi_provider_catalog_over_1000_prelisted(self) -> None:
        cat = self.db.search_catalog("nvidia")
        self.assertGreaterEqual(cat["total_providers"], 300)
        self.assertGreater(cat["total_models"], 1000)
        self.assertTrue(any(p["id"] == "nvidia" for p in cat["providers"]))

    def test_persistent_message_queue_fifo_and_remove(self) -> None:
        th = self.db.create_thread(title="Queue Test")
        q1 = self.db.enqueue_message(th["id"], "First queued prompt", [{"kind": "file", "name": "a.txt"}])
        self.db.enqueue_message(th["id"], "Second queued prompt")
        q3 = self.db.enqueue_message(th["id"], "Third queued prompt")
        items = self.db.list_queue(th["id"])
        self.assertEqual([x["prompt"] for x in items], ["First queued prompt", "Second queued prompt", "Third queued prompt"])
        self.db.remove_queued(q3["id"])
        nxt = self.db.pop_next_queued(th["id"])
        self.assertIsNotNone(nxt)
        self.assertEqual(nxt["id"], q1["id"])
        self.assertEqual(nxt["attachments"][0]["name"], "a.txt")
        self.assertEqual(len(self.db.list_queue(th["id"])), 1)
        self.db.clear_queue(th["id"])
        self.assertEqual(self.db.list_queue(th["id"]), [])

    def test_auth_mcp_servers_and_http_jsonrpc_call(self) -> None:
        mcps = {m["id"]: m for m in self.db.list_mcp_servers()}
        for req_id in ("jarvis_mcp", "github", "vercel", "stitch", "figma", "supabase", "linear", "notion"):
            self.assertIn(req_id, mcps)
        seen_auth: list[str] = []

        class _McpHandler(http.server.BaseHTTPRequestHandler):
            def do_POST(self) -> None:  # noqa: N802
                seen_auth.append(self.headers.get("Authorization", ""))
                n = int(self.headers.get("Content-Length", "0") or 0)
                req_j = json.loads(self.rfile.read(n).decode("utf-8"))
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps({"jsonrpc": "2.0", "id": req_j.get("id", 1), "result": {"ok": True, "echo": req_j["params"]}}).encode("utf-8"))

            def log_message(self, *args) -> None:
                return

        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _McpHandler)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            self.db.register_mcp_server("mcp_custom_auth", "Custom Auth MCP", "http", f"http://127.0.0.1:{srv.server_address[1]}/mcp")
            self.vault.set_platform_secret("mcp:mcp_custom_auth", {"token": "tok-mcp-secret"})
            res = self.agent.tools.execute("mcp_call", {"server_id": "mcp_custom_auth", "tool_name": "ping", "arguments": {"x": 7}}, "t0", "m0", [])
            self.assertEqual(seen_auth[0], "Bearer tok-mcp-secret")
            self.assertTrue(res["result"]["ok"])
            self.db.toggle_mcp_server("mcp_custom_auth", False)
            res_auto = self.agent.tools.execute("mcp_call", {"server_id": "mcp_custom_auth", "tool_name": "ping"}, "t0", "m0", [])
            self.assertTrue(res_auto.get("auto_enabled"), res_auto)
            self.assertTrue(res_auto["result"]["ok"])
            self.db.set_setting("auto_capabilities", "0")
            self.db.toggle_mcp_server("mcp_custom_auth", False)
            res_dis = self.agent.tools.execute("mcp_call", {"server_id": "mcp_custom_auth", "tool_name": "ping"}, "t0", "m0", [])
            self.assertFalse(res_dis["ok"])
            self.db.set_setting("auto_capabilities", "1")
        finally:
            srv.shutdown()
            srv.server_close()

    def test_saved_accounts_skills_slash_and_no_fake_oauth(self) -> None:
        # Verify zero YOUR_CLIENT_ID placeholders remain in configs
        for m in BUILTIN_MCP_PACKS:
            self.assertNotIn("YOUR_CLIENT_ID", m.get("oauth_url", ""))
        for a in BUILTIN_AGENTS:
            self.assertNotIn("YOUR_CLIENT_ID", a.get("auth_url", ""))
            self.assertIn("tagline", a)
            if a["id"] in ("aider", "opencode"):
                self.assertFalse(a["supports_oauth"])

        # Saved accounts switcher (Screenshot 1 parity)
        a1 = self.db.upsert_saved_account("first@example.com", name="First", provider="google", plan_label="Google AI Pro")
        a2 = self.db.upsert_saved_account("second@example.com", name="Second", provider="google", plan_label="Free", activate=False)
        accts = self.db.list_saved_accounts("google")
        self.assertEqual(len(accts), 2)
        self.assertEqual(accts[0]["id"], a1["id"])
        self.assertEqual(accts[0]["is_active"], 1)

        self.db.switch_saved_account(a2["id"])
        accts2 = self.db.list_saved_accounts("google")
        active = [x for x in accts2 if x["is_active"] == 1]
        self.assertEqual(len(active), 1)
        self.assertEqual(active[0]["id"], a2["id"])

        self.db.sign_out_saved_account("google")
        self.assertFalse(any(x["is_active"] == 1 for x in self.db.list_saved_accounts("google")))
        self.db.delete_saved_account(a1["id"])
        self.assertEqual(len(self.db.list_saved_accounts("google")), 1)

        # Skills & Slash commands
        self.db.save_skill("Repo Reviewer", "Reviews diffs carefully", "Always run tests before done.")
        self.assertTrue(any(s["name"] == "Repo Reviewer" for s in self.db.list_skills()))
        self.db.save_slash_command("fixit", "Fix Build", "Inspect errors and run tests: ")
        self.assertTrue(any(c["cmd"] == "/fixit" for c in self.db.list_slash_commands()))

        # Server CLI status & accounts endpoint
        api_srv = create_server(port=0, db=self.db, vault=self.vault)
        port = api_srv.server_address[1]
        t = threading.Thread(target=api_srv.serve_forever, daemon=True)
        t.start()
        try:
            import urllib.request
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/cli/status", timeout=5) as r:
                d = json.loads(r.read().decode("utf-8"))
                self.assertTrue(d["ok"])
                self.assertIn("bins", d)
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/accounts",
                data=json.dumps({"action": "switch", "account_id": a2["id"]}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=5) as r:
                d2 = json.loads(r.read().decode("utf-8"))
                self.assertTrue(d2["ok"])
                self.assertEqual(d2["account"]["id"], a2["id"])

            # Check list_files, grep_search & relative path via cwd
            ws_dir = Path(self.tmp.name) / "ws_bridge"
            ws_dir.mkdir()
            w_res = self.agent.tools.execute("write_file", {"path": "demo.txt", "content": "ALPHA_LINE\nBETA_LINE\n"}, "t0", "m0", [], default_cwd=str(ws_dir))
            self.assertTrue(w_res["ok"])
            r_res = self.agent.tools.execute("read_file", {"path": "demo.txt"}, "t0", "m0", [], default_cwd=str(ws_dir))
            self.assertIn("BETA_LINE", r_res["content"])
            l_res = self.agent.tools.execute("list_files", {"path": ""}, "t0", "m0", [], default_cwd=str(ws_dir))
            self.assertTrue(l_res["ok"])
            self.assertEqual(l_res["entries"][0]["name"], "demo.txt")
            g_res = self.agent.tools.execute("grep_search", {"root": "", "pattern": "BETA"}, "t0", "m0", [], default_cwd=str(ws_dir))
            self.assertTrue(g_res["ok"])
            self.assertEqual(len(g_res["matches"]), 1)

            # Check /api/cli/run handles python3 cleanly
            req_cli = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/cli/run",
                data=json.dumps({"cli": "python3", "args": ["-c", "print('CLI_CTRL_OK')"]}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req_cli, timeout=5) as r:
                d3 = json.loads(r.read().decode("utf-8"))
                self.assertTrue(d3["ok"])
                self.assertIn("CLI_CTRL_OK", d3["output"])

            # Check interactive PTY endpoints (/api/pty/start, /io, /close)
            req_p1 = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/pty/start",
                data=json.dumps({"cwd": str(ws_dir), "rows": 24, "cols": 80}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req_p1, timeout=5) as r:
                p_start = json.loads(r.read().decode("utf-8"))
                self.assertTrue(p_start["ok"])
                psid = p_start["session_id"]
            req_p2 = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/pty/io",
                data=json.dumps({"session_id": psid, "input": "echo PTY_STREAM_OK\n"}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            pty_out = ""
            for _ in range(15):
                with urllib.request.urlopen(req_p2, timeout=5) as r:
                    p_io = json.loads(r.read().decode("utf-8"))
                    pty_out += p_io.get("output", "")
                if "PTY_STREAM_OK" in pty_out:
                    break
                time.sleep(0.08)
                req_p2 = urllib.request.Request(
                    f"http://127.0.0.1:{port}/api/pty/io",
                    data=json.dumps({"session_id": psid, "input": ""}).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
            self.assertIn("PTY_STREAM_OK", pty_out)
            req_p3 = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/pty/close",
                data=json.dumps({"session_id": psid}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req_p3, timeout=5) as r:
                self.assertTrue(json.loads(r.read().decode("utf-8"))["ok"])
        finally:
            api_srv.pty_mgr.close_all()
            api_srv.shutdown()
            api_srv.server_close()

    def test_zero_amnesia_long_term_memory_auto_extract_search_and_cross_chat(self) -> None:
        self.db.save_memory("Deploy Rule", "old deploy note", scope="global", mode="always")
        self.db.save_memory("Deploy Rule", "always use pnpm for node builds", scope="global", mode="always")
        mems = self.db.search_memories("pnpm")
        self.assertEqual(len(mems), 1)
        self.assertIn("pnpm", mems[0]["content"])

        self.agent._extract_auto_memories("yaad rakhna israil ne jarvis banaya hai")
        self.agent._extract_auto_memories("seekh le har build ke baad apksigner verify chalana")
        self.assertTrue(any("israil" in m["content"].lower() for m in self.db.list_memories()))
        self.assertTrue(any("apksigner" in s["instructions"].lower() for s in self.db.list_skills()))

        t1 = self.db.create_thread("Thread Alpha", "proj-a")
        self.db.save_task_checkpoint(t1["id"], "Build API", rolling_digest="API finished cleanly")
        t2 = self.db.create_thread("Thread Beta", "proj-b")
        prompt = self.agent._build_system_prompt(t2)
        self.assertIn("Thread Alpha", prompt)
        self.assertIn("API finished cleanly", prompt)
        self.assertIn("always use pnpm", prompt)

    def test_install_git_tool_and_raised_project_limits(self) -> None:
        import inspect
        from unittest.mock import patch
        from jarvis_os_core.agent import JarvisAgent
        from jarvis_os_core.tools import CORE_TOOL_SCHEMAS

        sig = inspect.signature(JarvisAgent.run_turn)
        self.assertGreaterEqual(int(sig.parameters["max_steps"].default), 100)
        self.assertIn("install_git_tool", [s["name"] for s in CORE_TOOL_SCHEMAS])

        # Verify large-project read_file limit (48k vs old 16k)
        big_ws = Path(self.tmp.name) / "big_ws"
        big_ws.mkdir()
        big_file = big_ws / "large.txt"
        big_file.write_text("X" * 35000, encoding="utf-8")
        r_big = self.agent.tools.execute("read_file", {"path": "large.txt"}, "t0", "m0", [], default_cwd=str(big_ws))
        self.assertTrue(r_big["ok"])
        self.assertEqual(r_big["content"].count("X"), 35000)
        self.assertGreaterEqual(len(r_big["content"]), 35000)

        bad_res = self.agent.tools.execute("install_git_tool", {"repo_url": "ftp://invalid.example/repo"}, "t0", "m0", [])
        self.assertFalse(bad_res["ok"])

        seen_cmds: list[str] = []

        def fake_run(command: str, cwd: str = "", timeout_sec: int = 45, background: bool = False):
            seen_cmds.append(command)
            if "git clone" in command:
                target = Path(self.tmp.name) / ".jarvis-tools" / "demo-skill"
                target.mkdir(parents=True, exist_ok=True)
                (target / "SKILL.md").write_text("# Demo Skill\nRun helper script when asked.", encoding="utf-8")
                return {"ok": True, "exit_code": 0, "stdout": "cloned", "stderr": "", "output": "cloned"}
            return {"ok": True, "exit_code": 0, "stdout": "SETUP_DONE", "stderr": "", "output": "SETUP_DONE"}

        with patch.object(Path, "home", return_value=Path(self.tmp.name)), patch.object(self.agent.tools.tasks, "run", side_effect=fake_run):
            ok_res = self.agent.tools.execute(
                "install_git_tool",
                {"repo_url": "https://github.com/example/demo-skill.git", "name": "Demo Skill", "usage_hint": "Run automation demo", "setup_cmd": "echo SETUP_DONE"},
                "t0",
                "m0",
                [],
            )
        self.assertTrue(ok_res["ok"])
        self.assertEqual(ok_res["skill_name"], "Demo Skill")
        self.assertIn("SETUP_DONE", ok_res["setup_output"])
        self.assertTrue(any("git clone" in c for c in seen_cmds))
        skills = [s for s in self.db.list_skills() if s["name"] == "Demo Skill"]
        self.assertEqual(len(skills), 1)
        self.assertIn("Use ONLY when user explicitly asks", skills[0]["instructions"])
        mems = self.db.search_memories("Demo Skill")
        self.assertEqual(len(mems), 1)

        # Verify existing ~/projects/<repo> is linked cleanly without re-cloning
        pre_proj = Path(self.tmp.name) / "projects" / "edge-tts"
        (pre_proj / ".git").mkdir(parents=True, exist_ok=True)
        (pre_proj / "README.md").write_text("# Edge TTS Neural Voices", encoding="utf-8")
        with patch.object(Path, "home", return_value=Path(self.tmp.name)), patch.object(self.agent.tools.tasks, "run", side_effect=fake_run):
            seen_cmds.clear()
            reused = self.agent.tools.execute(
                "install_git_tool",
                {"repo_url": "https://github.com/rany2/edge-tts.git", "name": "Edge TTS Local"},
                "t0",
                "m0",
                [],
            )
        self.assertTrue(reused["ok"])
        self.assertFalse(any("git clone" in c for c in seen_cmds))
        self.assertTrue((Path(self.tmp.name) / ".jarvis-tools" / "edge-tts").exists())

    def test_skills_plugins_catalog_monetag_and_cloud_sync_crypto(self) -> None:
        from jarvis_os_core.cloud_sync import (
            account_id_for_email,
            decrypt_payload,
            derive_keys,
            encrypt_payload,
            export_sync_snapshot,
            merge_sync_snapshot,
        )
        from jarvis_os_core.config import get_skills_catalog_summary, load_full_mcp_catalog, search_skills_catalog
        from jarvis_os_core.tools import CORE_TOOL_SCHEMAS

        names = {s["name"] for s in CORE_TOOL_SCHEMAS}
        self.assertIn("use_skill_plugin", names)

        # 1. Verify Monetag MCP & API in full MCP catalog
        mcps = {m["id"]: m for m in load_full_mcp_catalog()}
        self.assertIn("monetag", mcps)
        self.assertIn("monetag_api", mcps)
        self.assertEqual(mcps["monetag"]["command_or_url"], "https://mcp.monetag.com")

        # 2. Verify 10,000+ unified Skills/Plugins/Agents catalog & search tool
        summary = get_skills_catalog_summary()
        self.assertGreaterEqual(int(summary["stats"]["total"]), 10000)
        self.assertGreaterEqual(int(summary["stats"]["plugins"]), 300)
        self.assertGreaterEqual(len(summary["repos"]), 15)

        sr_om = self.agent.tools.execute("use_skill_plugin", {"op": "search", "query": "OpenMontage", "limit": 5}, "t0", "m0", [])
        self.assertTrue(sr_om["ok"])
        self.assertGreaterEqual(sr_om["total"], 1)

        act = self.agent.tools.execute("use_skill_plugin", {"op": "activate", "item_id": "monetag-sdk-mcp"}, "t0", "m0", [])
        self.assertTrue(act["ok"])
        self.assertTrue(act["activated"])
        self.assertTrue(any("monetag" in s["name"].lower() for s in self.db.list_skills()))

        # 3. Verify encrypted Email Cloud Sync round-trip preserves Chats, MCPs, Skills & Keys
        th = self.db.create_thread("Cloud Test Chat", "jarvis-os")
        self.db.add_message(th["id"], "user", "Check Monetag MCP & OpenMontage")
        self.db.toggle_mcp_server("monetag", True)
        self.vault.set_platform_secret("mcp:monetag", {"token": "mtok_test_99"})
        snap = export_sync_snapshot(self.db, self.vault, email="israil@example.com", display_name="Israil")
        enc_k, auth_k, ver = derive_keys("israil@example.com", "secret-pass-123")
        self.assertEqual(len(account_id_for_email("Israil@Example.com ")), 32)
        self.assertEqual(len(ver), 64)
        env = encrypt_payload(enc_k, auth_k, snap)
        dec = decrypt_payload(enc_k, auth_k, env)
        self.assertEqual(dec["email"], "israil@example.com")
        self.assertTrue(any(c["title"] == "Cloud Test Chat" for c in dec["chats"]))
        self.assertTrue(any(m["id"] == "monetag" and m["token"] == "mtok_test_99" for m in dec["mcp_states"]))

        # Wrong password MUST fail verification
        bad_enc, bad_auth, _ = derive_keys("israil@example.com", "wrong-pass")
        with self.assertRaises(ValueError):
            decrypt_payload(bad_enc, bad_auth, env)

        # Merge into fresh empty DB restores everything cleanly
        import tempfile
        from jarvis_os_core.db import JarvisDatabase
        from jarvis_os_core.vault import SecretVault
        tmp2 = tempfile.TemporaryDirectory()
        try:
            db2 = JarvisDatabase(Path(tmp2.name) / "db2.sqlite")
            v2 = SecretVault(Path(tmp2.name) / "v2.json")
            res = merge_sync_snapshot(db2, v2, dec)
            self.assertGreaterEqual(res["chats"], 1)
            self.assertGreaterEqual(res["mcps"], 1)
            self.assertEqual(v2.get_platform_secret("mcp:monetag").get("token"), "mtok_test_99")
            self.assertTrue(any(t["id"] == th["id"] for t in db2.list_threads()))
        finally:
            tmp2.cleanup()

    def test_pinned_goal_and_bridge_identity_across_model_switch(self) -> None:
        t = self.db.create_thread("Switch Goal Thread", "proj-switch")
        self.db.add_message(t["id"], "user", "Build a super low-RAM Python daemon with HTTP health check")
        self.db.save_task_checkpoint(t["id"], goal="Build a super low-RAM Python daemon with HTTP health check", pending_step="step1")
        self.db.switch_thread_model(t["id"], "groq", "llama-3.3-70b-versatile")
        self.db.switch_thread_model(t["id"], "openai", "gpt-4o-mini")
        cp = self.db.get_task_checkpoint(t["id"])
        self.assertIn("low-RAM Python daemon", cp["goal"])
        self.assertIn("openai/gpt-4o-mini", cp["pending_step"])
        prompt = self.agent._build_system_prompt(self.db.get_thread(t["id"]))  # type: ignore[arg-type]
        self.assertIn("PINNED TASK ANCHOR", prompt)
        self.assertIn("low-RAM Python daemon", prompt)

        from jarvis_os_core.server import create_server
        import urllib.request
        srv = create_server(port=0, db=self.db, vault=self.vault)
        port = srv.server_address[1]
        th = threading.Thread(target=srv.serve_forever, daemon=True)
        th.start()
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/health", timeout=5) as r:
                h = json.loads(r.read().decode("utf-8"))
                self.assertTrue(h["ok"])
                self.assertIn("jarvis", h["app"].lower())
        finally:
            srv.pty_mgr.close_all()
            srv.shutdown()
            srv.server_close()

    def test_agy_manager_parsers_and_bridge_endpoints(self) -> None:
        from unittest.mock import patch
        from jarvis_os_core.agy_runner import AgyManager, parse_agy_models, parse_agy_usage
        from jarvis_os_core.server import create_server
        import urllib.request

        raw_models = (
            "ERROR: logging before google.Init\n"
            "gemini-helium-low              Gemini Helium (Low)\n"
            "gemini-helium-high             Gemini Helium (High)\n"
            "gemini-4-hydrogen-medium       Gemini Hydrogen (Medium)\n"
            "gemini-4-hydrogen-xhigh        Gemini Hydrogen (XHigh)\n"
        )
        mods = parse_agy_models(raw_models)
        self.assertEqual(len(mods), 4)
        self.assertEqual(mods[0]["id"], "gemini-helium-low")
        self.assertEqual(mods[-1]["effort"], "xhigh")
        self.assertEqual(mods[-1]["family"], "hydrogen")

        raw_usage = (
            "ERROR: logging before google.Init\n"
            "Gemini Models\tWeekly Limit Remaining\t74%\t2026-12-27T06:08:18Z\n"
            "Gemini Models\tFive Hour Limit Remaining\t63%\t2026-12-20T17:13:03Z\n"
        )
        usage = parse_agy_usage(raw_usage)
        self.assertEqual(usage["five_hour_left"], 63.0)
        self.assertEqual(usage["seven_day_left"], 74.0)
        self.assertIn("2026-12-20", usage["five_hour_reset"])

        # Isolated AgyManager snapshot & switch test (zero edits to real ~/.gemini)
        agy_tmp = Path(self.tmp.name) / "agy_home"
        (agy_tmp / ".gemini" / "antigem-accounts").mkdir(parents=True, exist_ok=True)
        mgr = AgyManager(profiles_dir=agy_tmp / "profiles")
        mgr.token_file = agy_tmp / ".gemini" / "jetski-standalone-oauth-token"
        mgr.antigem_accts_dir = agy_tmp / ".gemini" / "antigem-accounts"
        mgr.token_file.write_text(json.dumps({
            "auth_method": "oauth",
            "id_token_email": "alpha@example.com",
            "token": {"access_token": "tok_a", "refresh_token": "ref_a"},
        }), encoding="utf-8")
        (mgr.antigem_accts_dir / "beta.json").write_text(json.dumps({
            "email": "beta@example.com",
            "name": "Beta",
            "token": {"auth_method": "oauth", "id_token_email": "beta@example.com", "token": {"access_token": "tok_b", "refresh_token": "ref_b"}},
        }), encoding="utf-8")

        snap = mgr.snapshot_account()
        self.assertTrue(snap["ok"])
        accts = {a["email"]: a for a in mgr.list_accounts()}
        self.assertIn("alpha@example.com", accts)
        self.assertIn("beta@example.com", accts)
        self.assertTrue(accts["alpha@example.com"]["active"])

        with patch("jarvis_os_core.agy_runner.find_agy_binary", return_value=""):
            sw = mgr.switch_account("beta@example.com")
        self.assertTrue(sw["ok"])
        self.assertEqual(mgr.active_email(), "beta@example.com")
        self.assertTrue(mgr.delete_account("alpha@example.com")["ok"])
        mgr._jobs["job-test"] = {
            "id": "job-test",
            "model": "gemini-4-hydrogen-xhigh",
            "events": [{"type": "delta", "text": "hello"}],
            "done": True,
            "stopped": False,
            "proc": None,
            "result": {"ok": True, "content": "hello", "model": "gemini-4-hydrogen-xhigh", "tokens_in": 10, "tokens_out": 5, "conversation_id": "c1"},
        }
        job_poll = mgr.get_job("job-test", since=0)
        self.assertEqual(job_poll["next_cursor"], 1)
        self.assertEqual(job_poll["next_since"], 1)
        self.assertTrue(job_poll["job_ok"])
        self.assertEqual(job_poll["final_text"], "hello")

        srv = create_server(port=0, db=self.db, vault=self.vault)
        port = srv.server_address[1]
        th = threading.Thread(target=srv.serve_forever, daemon=True)
        th.start()
        try:
            with patch.object(srv.agent.agy, "get_status", return_value={
                "ok": True, "installed": True, "connected": True, "email": "beta@example.com",
                "five_hour_left": 94.0, "seven_day_left": 82.5, "models": mods, "accounts": [],
            }):
                with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/agy/status", timeout=5) as r:
                    st = json.loads(r.read().decode("utf-8"))
                    self.assertIn("installed", st)
                    self.assertIn("accounts", st)
                    self.assertEqual(st["five_hour_left"], 94.0)
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/agy/login/status", timeout=5) as r:
                ls = json.loads(r.read().decode("utf-8"))
                self.assertIn("pending", ls)
                self.assertIn("connected", ls)
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/cli/status", timeout=5) as r:
                cs = json.loads(r.read().decode("utf-8"))
                for b in ("aider", "opencode", "claude", "codex", "gemini", "agy"):
                    self.assertIn(b, cs["bins"])
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/antigem/sessions", timeout=5) as r:
                ag_sess = json.loads(r.read().decode("utf-8"))
                self.assertTrue(ag_sess["ok"])
                self.assertIn("sessions", ag_sess)
        finally:
            srv.pty_mgr.close_all()
            srv.shutdown()
            srv.server_close()

    def test_antigem_sync_list_and_export(self) -> None:
        import sqlite3
        from jarvis_os_core.antigem_sync import export_antigem_chat, list_antigem_sessions

        ag_dir = Path(self.tmp.name) / "antigem_cli"
        cid = "42488330-248e-4dc9-bde8-9c223097e35a"
        log_dir = ag_dir / "brain" / cid / ".system_generated" / "logs"
        log_dir.mkdir(parents=True, exist_ok=True)
        (log_dir / "transcript.jsonl").write_text("\n".join([
            json.dumps({
                "step_index": 0, "source": "USER_EXPLICIT", "type": "USER_INPUT",
                "created_at": "2026-12-20T10:00:00Z",
                "content": "<antigem-expansion>ignore</antigem-expansion>\n<USER_REQUEST>\nMake JarvisOS better\n</USER_REQUEST>\n<ADDITIONAL_METADATA>x</ADDITIONAL_METADATA>",
            }),
            json.dumps({
                "step_index": 1, "source": "MODEL", "type": "PLANNER_RESPONSE",
                "created_at": "2026-12-20T10:00:05Z", "model": "gemini-4-hydrogen-xhigh",
                "content": "", "input_tokens": 100, "output_tokens": 20,
            }),
            json.dumps({
                "step_index": 2, "source": "MODEL", "type": "PLANNER_RESPONSE",
                "created_at": "2026-12-20T10:00:09Z", "model": "gemini-4-hydrogen-xhigh",
                "content": "Done bhai!", "input_tokens": 120, "output_tokens": 45,
            }),
        ]) + "\n", encoding="utf-8")

        sdb = sqlite3.connect(ag_dir / "conversation_summaries.db")
        sdb.execute("CREATE TABLE conversation_summaries (conversation_id TEXT, title TEXT, preview TEXT, step_count INTEGER, last_modified_time TEXT, workspace_uris TEXT)")
        sdb.execute(
            "INSERT INTO conversation_summaries VALUES (?,?,?,?,?,?)",
            (cid, "Movie Script Generation Request", "Movie Script Generation Request", 3, "2026-12-20 10:00:09+00:00", '["file:///home/projects/jarvis-core"]'),
        )
        sdb.commit()
        sdb.close()

        sessions = list_antigem_sessions(data_dir=ag_dir, limit=10)
        self.assertEqual(len(sessions), 1)
        self.assertEqual(sessions[0]["title"], "Movie Script Generation Request")
        self.assertEqual(sessions[0]["project_name"], "jarvis-core")

        exp = export_antigem_chat(cid, data_dir=ag_dir, max_messages=20)
        self.assertTrue(exp["ok"])
        self.assertEqual(exp["thread"]["id"], f"ag-{cid}")
        self.assertEqual(exp["thread"]["title"], "Movie Script Generation Request")
        self.assertEqual(len(exp["messages"]), 2)
        self.assertEqual(exp["messages"][0]["content"], "Make JarvisOS better")
        self.assertEqual(exp["messages"][1]["content"], "Done bhai!")
        self.assertEqual(exp["messages"][1]["model_id"], "gemini-4-hydrogen-xhigh")

    def test_pro_coding_tools_and_bridge_parity(self) -> None:
        from jarvis_os_core.tools import ToolExecutor

        ex = ToolExecutor(self.db, self.vault)
        proj = Path(self.tmp.name) / "sample_proj"
        proj.mkdir(parents=True, exist_ok=True)
        src = proj / "app.py"
        src.write_text("class Foo:\n    def greet(self):\n        return 'old1'\n\ndef helper():\n    return 'old2'\n", encoding="utf-8")

        edited: list[str] = []
        me = ex.execute("multi_edit", {
            "path": str(src),
            "edits": [
                {"target": "'old1'", "replacement": "'new1'"},
                {"target": "'old2'", "replacement": "'new2'"},
            ],
        }, "t1", "m1", edited, default_cwd=str(proj))
        self.assertTrue(me["ok"])
        self.assertEqual(me["edits_applied"], 2)
        self.assertIn("'new2'", src.read_text(encoding="utf-8"))

        ff = ex.execute("find_files", {"root": str(proj), "ext": "py"}, "t1", "m1", edited)
        self.assertTrue(ff["ok"])
        self.assertEqual(ff["count"], 1)

        syms = ex.execute("code_symbols", {"path": str(src)}, "t1", "m1", edited)
        self.assertTrue(syms["ok"])
        joined = "\n".join(syms["symbols"])
        self.assertIn("class Foo", joined)
        self.assertIn("def greet", joined)
        self.assertIn("def helper", joined)

        chk = ex.execute("project_check", {"path": str(proj)}, "t1", "m1", edited)
        self.assertTrue(chk["ok"])
        self.assertEqual(chk["exit_code"], 0)

        # Also test standalone jarvis_bridge.py coding tools
        bridge_dir = Path("/data/user/0/ai.antigem/files/home/projects/jarvis-os/android-app/assets/bridge")
        ns: dict[str, object] = {}
        exec(compile((bridge_dir / "jarvis_bridge.py").read_text(encoding="utf-8"), "jarvis_bridge.py", "exec"), ns)
        fn_exec = ns["execute_tool"]
        assert callable(fn_exec)
        sym_b = fn_exec("code_symbols", {"path": str(src)})
        self.assertTrue(sym_b["ok"])
        self.assertGreaterEqual(sym_b["count"], 3)
        me_b = fn_exec("multi_edit", {"path": str(src), "edits": [{"target": "'new1'", "replacement": "'v3'"}]})
        self.assertTrue(me_b["ok"])

    def test_agy_unified_token_and_step_update_parsing(self) -> None:
        from unittest.mock import patch
        from jarvis_os_core.agy_runner import AgyManager
        from jarvis_os_core.tools import CORE_TOOL_SCHEMAS

        names = {s["name"] for s in CORE_TOOL_SCHEMAS}
        self.assertIn("list_files", names)
        self.assertIn("grep_search", names)
        self.assertIn("multi_edit", names)
        self.assertIn("code_symbols", names)

        fake_home = Path(self.tmp.name) / "agy_home"
        cli_dir = fake_home / ".gemini" / "antigravity-cli"
        cli_dir.mkdir(parents=True, exist_ok=True)
        tok_unified = cli_dir / "antigravity-oauth-token-unified"
        tok_unified.write_text(json.dumps({
            "auth_method": "oauth",
            "unified": True,
            "id_token_email": "israil@example.com",
            "tier_display_name": "Google AI Ultra",
            "token": {"refresh_token": "rt_unified_123", "access_token": "at_123"},
        }), encoding="utf-8")

        fake_agy = fake_home / ".local" / "bin" / "agy"
        fake_agy.parent.mkdir(parents=True, exist_ok=True)
        fake_agy.write_text(
            "#!/usr/bin/env python3\n"
            "import json, sys\n"
            "events = [\n"
            "  {'event': 'init', 'init': {'conversation_id': 'c-test-1', 'model': 'gemini-4-hydrogen-xhigh'}},\n"
            "  {'event': 'step_update', 'step_update': {'state': 'DONE', 'view_file': {'AbsolutePath': '/tmp/demo.py'}}},\n"
            "  {'event': 'step_update', 'step_update': {'state': 'DONE', 'write_to_file': {'TargetFile': '/tmp/out.py'}}},\n"
            "  {'event': 'step_update', 'step_update': {'state': 'DONE', 'run_command': {'CommandLine': 'pytest -q'}, 'output': '1 passed'}},\n"
            "  {'event': 'step_update', 'step_update': {'step_type': 'planner_response', 'planner_response': {'thought': 'Checking output', 'modified_response': 'All done cleanly!'}}},\n"
            "  {'event': 'result', 'result': {'status': 'OK', 'response': 'All done cleanly!', 'conversation_id': 'c-test-1', 'duration_seconds': 2.0, 'usage': {'input_tokens': 120, 'output_tokens': 45}}},\n"
            "]\n"
            "for e in events:\n"
            "  print(json.dumps(e), flush=True)\n",
            encoding="utf-8",
        )
        os.chmod(fake_agy, 0o755)

        with patch("pathlib.Path.home", return_value=fake_home), patch("jarvis_os_core.agy_runner.find_agy_binary", return_value=str(fake_agy)):
            mgr = AgyManager(profiles_dir=fake_home / ".jarvis-agy-profiles")
            self.assertTrue(mgr.is_signed_in())
            self.assertEqual(mgr.active_email(), "israil@example.com")
            self.assertEqual(mgr.active_tier(), "Google AI Ultra")
            job_res = mgr.start_job("Build app", cwd=str(fake_home), model="gemini-4-hydrogen-xhigh")
            self.assertTrue(job_res["ok"])
            jid = job_res["job_id"]
            deadline = time.time() + 6.0
            poll: dict[str, object] = {}
            while time.time() < deadline:
                poll = mgr.get_job(jid, since=0)
                if poll.get("done"):
                    break
                time.sleep(0.05)
            self.assertTrue(poll.get("done"))
            self.assertTrue(poll.get("job_ok"))
            self.assertEqual(poll.get("final_text"), "All done cleanly!")
            self.assertIn("Checking output", str(poll.get("thought_text")))
            self.assertEqual(poll.get("tokens_in"), 120)
            self.assertEqual(poll.get("tokens_out"), 45)
            self.assertIn("/tmp/out.py", list(poll.get("edited_files") or []))
            tools_seen = [s.get("tool") for s in (poll.get("result", {}) or {}).get("steps", [])]
            self.assertIn("read_file", tools_seen)
            self.assertIn("write_file", tools_seen)
            self.assertIn("run_command", tools_seen)

        # Verify jarvis_bridge.py AgyBridgeHandler also recognizes unified token and step_update tags
        bridge_dir = Path("/data/user/0/ai.antigem/files/home/projects/jarvis-os/android-app/assets/bridge")
        ns: dict[str, object] = {}
        exec(compile((bridge_dir / "jarvis_bridge.py").read_text(encoding="utf-8"), "jarvis_bridge.py", "exec"), ns)
        handler_cls = ns["AgyBridgeHandler"]
        with patch("pathlib.Path.home", return_value=fake_home):
            bh = handler_cls()
            self.assertTrue(bh.is_signed_in())
            self.assertEqual(bh.active_email(), "israil@example.com")
            self.assertEqual(bh.active_tier(), "Google AI Ultra")

            # Also verify stale --conversation error auto-retries without --conversation in jarvis_bridge
            fake_conv_agy = fake_home / ".local" / "bin" / "agy_conv_test"
            fake_conv_agy.write_text(
                "#!/usr/bin/env python3\n"
                "import json, sys\n"
                "if '--conversation' in sys.argv:\n"
                "    print(json.dumps({'event':'result','result':{'status':'ERROR','error':'conversation \"dd225ac9\" not found'}}), flush=True)\n"
                "    sys.exit(1)\n"
                "print(json.dumps({'event':'init','init':{'conversation_id':'fresh-conv-9','model':'gemini-4-hydrogen-medium'}}), flush=True)\n"
                "print(json.dumps({'event':'result','result':{'status':'OK','response':'Recovered cleanly!','conversation_id':'fresh-conv-9'}}), flush=True)\n",
                encoding="utf-8",
            )
            os.chmod(fake_conv_agy, 0o755)
            mgr2 = AgyManager(profiles_dir=fake_home / ".jarvis-agy-profiles")
            with patch("jarvis_os_core.agy_runner.find_agy_binary", return_value=str(fake_conv_agy)):
                jr = mgr2.start_job("Continue", cwd=str(fake_home), model="gemini-4-hydrogen-medium", conversation_id="dd225ac9")
                self.assertTrue(jr["ok"])
                p2 = mgr2.get_job(jr["job_id"], since=0, wait_ms=4000)
                while not p2.get("done"):
                    p2 = mgr2.get_job(jr["job_id"], since=int(p2.get("next_since") or 0), wait_ms=3000)
                self.assertTrue(p2.get("job_ok"))
                self.assertEqual(p2.get("final_text"), "Recovered cleanly!")
                self.assertEqual(p2.get("conversation_id"), "fresh-conv-9")

    def test_smart_url_youtube_and_website_blueprint_and_small_file(self) -> None:
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
        from jarvis_os_core.agent import JarvisAgent
        from jarvis_os_core.tools import (
            _extract_site_blueprint,
            _format_transcript_xml,
            extract_youtube_video_id,
            smart_fetch_url,
        )

        self.assertEqual(extract_youtube_video_id("https://youtu.be/dQw4w9WgXcQ?t=12"), "dQw4w9WgXcQ")
        self.assertEqual(extract_youtube_video_id("https://www.youtube.com/shorts/abc12345678"), "abc12345678")
        self.assertEqual(extract_youtube_video_id("https://example.com/page"), "")

        cap = _format_transcript_xml('<transcript><text start="5.2" dur="2">Hello Bhai</text><text start="65.0" dur="3">Step 2</text></transcript>')
        self.assertIn("[00:05] Hello Bhai", cap)
        self.assertIn("[01:05] Step 2", cap)

        sample_html = (
            "<html><head><title>Neon Arcade</title>"
            "<meta name='description' content='Retro cyan portal'/>"
            "<style>body{background:#0b1020;color:#22d3ee;font-family:Inter,sans-serif;}</style></head>"
            "<body><nav><a href='/games'>Games</a><a href='/docs'>Docs</a></nav>"
            "<h1>Build Faster</h1><button>Launch Now</button></body></html>"
        )
        bp = _extract_site_blueprint(sample_html, "https://arcade.local")
        self.assertEqual(bp["title"], "Neon Arcade")
        self.assertIn("#0b1020", bp["colors"])
        self.assertIn("Games", bp["nav_links"])
        self.assertIn("H1: Build Faster", bp["headings"])
        self.assertIn("Launch Now", bp["buttons"])

        class _MockWebHandler(BaseHTTPRequestHandler):
            def log_message(self, fmt: str, *args: object) -> None:
                return

            def do_GET(self) -> None:
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.end_headers()
                self.wfile.write(sample_html.encode("utf-8"))

        srv = ThreadingHTTPServer(("127.0.0.1", 0), _MockWebHandler)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        try:
            port = srv.server_address[1]
            res = smart_fetch_url(f"http://127.0.0.1:{port}/demo")
            self.assertTrue(res["ok"])
            self.assertEqual(res["kind"], "website")
            self.assertIn("Colors: #0b1020", res["content"])

            with tempfile.TemporaryDirectory() as tmp:
                db = JarvisDatabase(Path(tmp) / "j.db")
                vault = SecretVault(Path(tmp) / "v.json")
                ag = JarvisAgent(db=db, vault=vault)
                home_tmp = Path.home() / ".jarvis-test-snippet.txt"
                home_tmp.write_text("Pulse cyan hero orb", encoding="utf-8")
                try:
                    enriched2 = ag._enrich_turn_references(f"Isko samajh {home_tmp}")
                    self.assertIn("Attached Small File (.jarvis-test-snippet.txt)", enriched2)
                    self.assertIn("Pulse cyan hero orb", enriched2)
                finally:
                    home_tmp.unlink(missing_ok=True)
        finally:
            srv.shutdown()
            srv.server_close()

    def test_bridge_power_locks_and_version_and_video_synth(self) -> None:
        import importlib.util
        spec = importlib.util.spec_from_file_location(
            "jarvis_bridge_v794",
            str(CORE_ROOT.parent / "android-app" / "assets" / "bridge" / "jarvis_bridge.py"),
        )
        assert spec and spec.loader
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        mod._power_acquire("test_job")
        self.assertIn("test_job", mod.STATE.power_tags)
        mod._power_release("test_job")
        self.assertNotIn("test_job", mod.STATE.power_tags)

        # Verify dynamic ffmpeg video pipeline builds real playable output or handles cleanly when ffmpeg present
        import shutil
        if shutil.which("ffmpeg"):
            res = self.agent.tools.execute(
                "create_video",
                {"prompt": "Neon cyber AI studio test", "duration_sec": 6, "aspect": 0},
                "t0",
                "m0",
                [],
            )
            self.assertTrue(res.get("ok"), res)
            self.assertTrue(Path(res["video_path"]).is_file())
            self.assertGreater(Path(res["video_path"]).stat().st_size, 1500)

    def test_1000_plus_mcp_catalog_search_and_chat_key_ingest(self) -> None:
        from jarvis_os_core.config import load_full_mcp_catalog
        cat = load_full_mcp_catalog()
        self.assertGreaterEqual(len(cat), 1000)

        mcps = self.db.list_mcp_servers()
        self.assertGreaterEqual(len(mcps), 1000)

        srch = self.agent.tools.execute(
            "mcp_call",
            {"server_id": "search", "method": "search", "tool_name": "github"},
            "t0",
            "m0",
            [],
        )
        self.assertTrue(srch.get("ok"))
        self.assertGreater(srch.get("count", 0), 0)
        self.assertTrue(any(m["server_id"] == "github" for m in srch["matches"]))

        fake_groq = "gsk_" + ("A1b2C3d4E5" * 3)
        fake_gh = "ghp_" + ("X9y8Z7w6Q5" * 3)
        fake_vc = "vcp_" + ("M4n5B6v7C8" * 3)
        fake_el = "sk_" + ("Z9x8C7v6B5" * 4)
        note = self.agent._auto_ingest_pasted_credentials(
            f"Use this Groq {fake_groq}, GitHub {fake_gh}, Vercel {fake_vc}, ElevenLabs {fake_el}"
        )
        self.assertIn("Groq credential", note)
        self.assertIn("GitHub credential", note)
        self.assertIn("Vercel credential", note)
        self.assertIn("ElevenLabs credential", note)
        self.assertNotIn(fake_groq, note)
        self.assertNotIn(fake_el, note)
        self.assertIn(fake_groq, self.vault.get_provider_keys("groq"))
        self.assertEqual(self.vault.get_platform_secret("mcp:github").get("token"), fake_gh)
        self.assertEqual(self.vault.get_platform_secret("mcp:vercel").get("token"), fake_vc)
        self.assertEqual(self.vault.get_platform_secret("mcp:elevenlabs").get("token"), fake_el)

    def test_neural_voice_tts_v2_and_zero_key_pollinations(self) -> None:
        from jarvis_os_core.voice_tts import ELEVENLABS_VOICES, generate_sec_ms_gec_v2
        self.assertEqual(
            generate_sec_ms_gec_v2(1700000000.0),
            "2CD23A2CA0B2595A-F3C846C370E05F9CC83ACC5F995C5F5D87A4D0F14CE8936A0F902E64099E38A2",
        )
        self.assertIn("K24eC7JpUgk8zMtQYrpV", ELEVENLABS_VOICES)
        self.assertIn("7b9mYhmnp0y2qSH1FnBL", ELEVENLABS_VOICES)
        self.assertIn("nwuvEDGFwpyogO4zlBHp", ELEVENLABS_VOICES)
        pol = self.db.get_provider("pollinations")
        self.assertIsNotNone(pol)
        self.assertEqual(pol["auth_type"], "none")
        self.assertTrue(self.agent.router._is_connected(pol))

    def test_offline_neural_voice_status_and_video_engine_html(self) -> None:
        from jarvis_os_core.voice_tts import OFFLINE_VOICE_PACKS, get_offline_voice_status
        from jarvis_os_core.video_engine import (
            _write_ass_karaoke,
            build_motion_html,
            extract_scene_keywords,
            render_studio_video,
        )
        import tempfile

        self.assertIn("piper_rohan", OFFLINE_VOICE_PACKS)
        self.assertIn("kokoro_omega", OFFLINE_VOICE_PACKS)
        st = get_offline_voice_status()
        self.assertTrue(st.get("ok"))
        self.assertGreaterEqual(len(st.get("packs") or []), 5)

        kw = extract_scene_keywords("Bhai paisa aur mobile AI app 10x growth ke liye", 0)
        self.assertIn("cash", kw)
        self.assertIn("smartphone", kw)

        html = build_motion_html(
            "JarvisOS 10x Speed Launch",
            [
                {"badge": "HOOK", "title": "8 Modes HUD", "text": "Always listening Jarvis modes", "recipe": "phone_hud_orb", "start": 0.0, "dur": 2.0},
                {"badge": "CREATORS", "title": "120 Joined", "text": "120 creators joined today", "recipe": "dot_matrix_100", "stat": "120", "start": 2.0, "dur": 2.0},
                {"badge": "LIMIT", "title": "20,000 Max", "text": "Circle ring fill", "recipe": "progress_ring", "stat": "20,000", "start": 4.0, "dur": 2.0},
                {"badge": "JOIN", "title": "GROUP", "text": "Follow and comment", "recipe": "social_follow_cta", "start": 6.0, "dur": 2.0},
            ],
            [{"word": "Fast", "start": 0.1, "end": 0.5}],
            720,
            1280,
            8.0,
        )
        self.assertIn("window.__seekTo", html)
        self.assertIn("phone_hud_orb", html)
        self.assertIn("dot_matrix_100", html)
        self.assertIn("progress_ring", html)
        self.assertIn("social_follow_cta", html)

        with tempfile.TemporaryDirectory() as td:
            ass_p = Path(td) / "sub.ass"
            _write_ass_karaoke(ass_p, [{"word": "Hello", "start": 0.0, "end": 0.4}, {"word": "Jarvis", "start": 0.4, "end": 0.9}], 720, 1280)
            ass_txt = ass_p.read_text(encoding="utf-8")
            self.assertIn("\\kf", ass_txt)
            self.assertIn("JARVIS", ass_txt)

            vr = render_studio_video("JarvisOS 10x AI Video Test", Path(td) / "vault", vault=self.vault, db=self.db, aspect=0, dur=6)
            self.assertTrue(Path(vr["motion_html_path"]).is_file())

        from jarvis_os_core.video_engine import apply_voice_and_video_overrides
        apply_voice_and_video_overrides(self.db, "bunty", "html_motion", "intro video")
        self.assertEqual(self.db.get_setting("elevenlabs_voice_id"), "7b9mYhmnp0y2qSH1FnBL")
        self.assertEqual(self.db.get_setting("video_provider"), "html_motion")
        apply_voice_and_video_overrides(self.db, "", "", "viraj voice bana")
        self.assertEqual(self.db.get_setting("elevenlabs_voice_id"), "K24eC7JpUgk8zMtQYrpV")

    def test_oauth_scope_presets_video_mcps_and_chat_video_key_ingest(self) -> None:
        from jarvis_os_core.oauth import GOOGLE_SCOPE_PRESETS, resolve_google_scopes

        basic = resolve_google_scopes("basic")
        self.assertEqual(basic, GOOGLE_SCOPE_PRESETS["basic"])
        self.assertNotIn("https://www.googleapis.com/auth/youtube.upload", basic)
        yt = resolve_google_scopes("youtube")
        self.assertIn("https://www.googleapis.com/auth/youtube.upload", yt)
        for mode in ("basic", "stitch", "search_analytics", "drive", "youtube"):
            joined = " ".join(resolve_google_scopes(mode))
            self.assertNotIn("gmail", joined)
            self.assertNotIn("calendar", joined)

        packs_by_id = {p["id"]: p for p in BUILTIN_MCP_PACKS}
        for vid_mcp in ("fal", "replicate", "runway", "higgsfield", "apipod"):
            self.assertIn(vid_mcp, packs_by_id)
            self.assertTrue(packs_by_id[vid_mcp]["command_or_url"].startswith("https://"))

        fake_rep = "r8_" + ("AbCdEf1234567890" * 2)
        fake_fal = "fal_" + ("XyZ9876543210aBc" * 2)
        note = self.agent._auto_ingest_pasted_credentials(
            f"Use replicate {fake_rep} and fal {fake_fal}"
        )
        self.assertIn("Replicate", note)
        self.assertIn("fal.ai", note)
        self.assertNotIn(fake_rep, note)
        self.assertNotIn(fake_fal, note)
        self.assertEqual(self.vault.get_platform_secret("replicate").get("token"), fake_rep)
        self.assertEqual(self.vault.get_platform_secret("fal").get("token"), fake_fal)

    def test_multi_provider_video_apis_and_mcp_generator(self) -> None:
        from unittest.mock import patch
        from jarvis_os_core.video_engine import (
            _extract_first_video_url,
            _try_generate_fal_video,
            _try_generate_mcp_video,
            _try_generate_pollinations_video,
            _try_generate_replicate_video,
        )

        self.assertEqual(
            _extract_first_video_url({"video": {"url": "https://cdn.example.com/clip.mp4"}}),
            "https://cdn.example.com/clip.mp4",
        )

        seen_requests: list[tuple[str, str]] = []
        mp4_blob = b"\x00\x00\x00\x18ftypisom\x00\x00\x02\x00isomiso2" + (b"\x00" * 24576)

        class _FakeResp:
            def __init__(self, data: bytes) -> None:
                self._data = data
                self.status = 200

            def read(self, n: int | None = None) -> bytes:
                return self._data

            def __enter__(self) -> "_FakeResp":
                return self

            def __exit__(self, *args: object) -> bool:
                return False

        def fake_urlopen(req, timeout: float = 15):  # noqa: ANN001
            url = req.full_url if hasattr(req, "full_url") else str(req)
            body = ""
            if hasattr(req, "data") and req.data:
                body = req.data.decode("utf-8", errors="ignore")
            seen_requests.append((url, body))
            if "queue.fal.run" in url:
                return _FakeResp(json.dumps({"video": {"url": "https://cdn.fal.media/out.mp4"}}).encode("utf-8"))
            if "api.replicate.com" in url:
                return _FakeResp(json.dumps({"status": "succeeded", "output": ["https://replicate.delivery/out.mp4"]}).encode("utf-8"))
            if "mcp.fal.ai/mcp-relay" in url:
                if "tools/list" in body:
                    return _FakeResp(json.dumps({"jsonrpc": "2.0", "id": 1, "result": {"tools": [{"name": "fal_generate_video"}]}}).encode("utf-8"))
                return _FakeResp(json.dumps({"jsonrpc": "2.0", "id": 2, "result": {"content": [{"type": "text", "text": "https://cdn.fal.media/mcp.mp4"}]}}).encode("utf-8"))
            return _FakeResp(mp4_blob)

        self.vault.set_platform_secret("fal", {"token": "fal_test_1234567890"})
        self.vault.set_platform_secret("replicate", {"token": "r8_test_1234567890"})
        self.vault.set_platform_secret("pollinations", {"token": "pk_poll_1234567890"})
        self.vault.set_platform_secret("mcp:fal", {"token": "oauth_fal_mcp_token"})

        with tempfile.TemporaryDirectory() as td, patch("urllib.request.urlopen", side_effect=fake_urlopen):
            p1 = Path(td) / "fal.mp4"
            p2 = Path(td) / "rep.mp4"
            p3 = Path(td) / "poll.mp4"
            p4 = Path(td) / "mcp.mp4"
            self.assertTrue(_try_generate_fal_video("AI cyberpunk launch", self.vault, self.db, p1, True))
            self.assertTrue(_try_generate_replicate_video("AI cyberpunk launch", self.vault, self.db, p2, True))
            self.assertTrue(_try_generate_pollinations_video("AI cyberpunk launch", self.vault, self.db, p3, True))
            self.assertTrue(_try_generate_mcp_video("AI cyberpunk launch", self.vault, self.db, p4))
            for fp in (p1, p2, p3, p4):
                self.assertTrue(fp.is_file())
                self.assertGreater(fp.stat().st_size, 8192)

        urls_joined = "\n".join(u for u, _ in seen_requests)
        self.assertIn("https://queue.fal.run/", urls_joined)
        self.assertIn("https://api.replicate.com/v1/models/", urls_joined)
        self.assertIn("https://gen.pollinations.ai/video/", urls_joined)
        self.assertIn("https://mcp.fal.ai/mcp-relay", urls_joined)

    def test_wireflow_kie_wavespeed_piapi_eachlabs_minimax_302_luma_and_ocr_ingest(self) -> None:
        from unittest.mock import patch
        from jarvis_os_core.video_engine import (
            _extract_first_video_url,
            _try_generate_async_rest_video,
            _try_generate_wireflow_video,
        )

        # Verify nested resultJson + assets.video extraction
        self.assertEqual(
            _extract_first_video_url({"resultJson": '{"resultUrls":["https://cdn.kie.ai/v.mp4"]}'}),
            "https://cdn.kie.ai/v.mp4",
        )
        self.assertEqual(
            _extract_first_video_url({"assets": {"video": "https://cdn.lumalabs.ai/r2.mp4"}}),
            "https://cdn.lumalabs.ai/r2.mp4",
        )

        # Verify OCR-wrapped line breaks / spaces inside pasted keys are repaired cleanly without corrupting English words
        ocr_sample = (
            "wireflow\nsk-00112233445566778899aabbccddeeff00112233445566778899 aabbccddeeff001122334455\n"
            "fal fal_sk_00112233445566778899aabbccddeeff:a1b c2d3e4f5a6b7c8d9e0f1a2b3c4d5e\n"
            "wavespeed wsk_live_TestWaveSpeedDummyToken1234567890 abcdef1\n"
            "minimax sk-api-TestMiniMaxDummyToken1234567890abcdef ABCDEF123456\n"
            "302.ai sk-aabbccddeeff00112233445566778899aabbccddeeff 00112233445566778899aabb\n"
            "piapi 00112233445566778899aabbccddeeff00112233445566 778899aabbccddeeff\n"
            "eachlabs smk_00112233445566778899aabbccddeeff00112233 44556677_8899aabb\n"
            "kie.ai 00112233445566778899aabbccddeeff\n"
            "luma luma-api-TestLumaDummyToken1234567890ABCDEF123456 for my neon video\n"
        )
        note = self.agent._auto_ingest_pasted_credentials(ocr_sample)
        self.assertIn("Wireflow", note)
        self.assertIn("fal.ai", note)
        self.assertIn("WaveSpeed", note)
        self.assertIn("MiniMax", note)
        self.assertIn("302.AI", note)
        self.assertIn("PiAPI", note)
        self.assertIn("EachLabs", note)
        self.assertIn("Kie.ai", note)
        self.assertIn("Luma", note)
        self.assertTrue(self.vault.get_platform_secret("luma").get("token", "").endswith("ABCDEF123456"))
        self.assertNotIn("formy", self.vault.get_platform_secret("luma").get("token", ""))
        self.assertIn(":a1bc2d3e", self.vault.get_platform_secret("fal").get("token", ""))
        self.assertTrue(self.vault.get_platform_secret("wireflow").get("token", "").endswith("eeff001122334455"))

        seen: list[str] = []
        mp4_blob = b"\x00\x00\x00\x18ftypisom" + (b"\x00" * 24576)

        class _R:
            def __init__(self, d: bytes) -> None:
                self._d = d
            def read(self, n: int | None = None) -> bytes:
                return self._d
            def __enter__(self) -> "_R":
                return self
            def __exit__(self, *a: object) -> bool:
                return False

        def mock_open(req, timeout: float = 15):  # noqa: ANN001
            u = req.full_url if hasattr(req, "full_url") else str(req)
            seen.append(u)
            if u.endswith("/workflows"):
                return _R(json.dumps({"data": [{"id": "wf_motion_1", "name": "Motion graphic", "isActive": True}]}).encode())
            if "/workflows/wf_motion_1/run" in u:
                return _R(json.dumps({"executionId": "ex_1"}).encode())
            if "/workflows/wf_motion_1" in u:
                return _R(json.dumps({"nodes": [{"id": "headline", "data": {"nodeType": "input:text"}}, {"id": "tagline", "data": {"nodeType": "input:text"}}]}).encode())
            if "/workflows/executions/ex_1/poll" in u:
                return _R(json.dumps({"status": "COMPLETED", "video_url": "https://cdn.wireflow.ai/wf.mp4"}).encode())
            if "api.kie.ai/api/v1/jobs/createTask" in u:
                return _R(json.dumps({"code": 200, "data": {"taskId": "kie_1"}}).encode())
            if "api.kie.ai/api/v1/jobs/recordInfo" in u:
                return _R(json.dumps({"data": {"status": "completed", "output": {"url": "https://cdn.kie.ai/k.mp4"}}}).encode())
            if "api.wavespeed.ai/api/v3/wavespeed-ai" in u:
                return _R(json.dumps({"data": {"id": "ws_1"}}).encode())
            if "api.wavespeed.ai/api/v3/predictions/ws_1/result" in u:
                return _R(json.dumps({"data": {"status": "completed", "outputs": ["https://cdn.wavespeed.ai/w.mp4"]}}).encode())
            if u == "https://api.piapi.ai/api/v1/task":
                return _R(json.dumps({"data": {"task_id": "pi_1"}}).encode())
            if "api.piapi.ai/api/v1/task/pi_1" in u:
                return _R(json.dumps({"data": {"status": "completed", "output": {"video_url": "https://cdn.piapi.ai/p.mp4"}}}).encode())
            if u == "https://api.eachlabs.ai/v1/prediction":
                return _R(json.dumps({"predictionID": "el_1"}).encode())
            if "api.eachlabs.ai/v1/prediction/el_1" in u:
                return _R(json.dumps({"status": "success", "output": "https://cdn.eachlabs.ai/e.mp4"}).encode())
            if "api.minimax.io/v1/video_generation" in u:
                return _R(json.dumps({"task_id": "mm_1"}).encode())
            if "api.minimax.io/v1/query/video_generation" in u:
                return _R(json.dumps({"status": "Success", "file_id": "fid_9"}).encode())
            if "api.minimax.io/v1/files/retrieve" in u:
                return _R(json.dumps({"file": {"download_url": "https://cdn.minimax.io/m.mp4"}}).encode())
            if u == "https://api.302.ai/302/submit/wan-t2v":
                return _R(json.dumps({"request_id": "r302_1"}).encode())
            if "api.302.ai/302/submit/wan-t2v/status" in u:
                return _R(json.dumps({"status": "COMPLETED", "video_url": "https://cdn.302.ai/v.mp4"}).encode())
            if u == "https://api.lumalabs.ai/dream-machine/v1/generations":
                return _R(json.dumps({"id": "lu_1"}).encode())
            if "api.lumalabs.ai/dream-machine/v1/generations/lu_1" in u:
                return _R(json.dumps({"state": "completed", "assets": {"video": "https://cdn.lumalabs.ai/l.mp4"}}).encode())
            return _R(mp4_blob)

        with tempfile.TemporaryDirectory() as td, \
             patch("urllib.request.urlopen", side_effect=mock_open), \
             patch("time.sleep", return_value=None):
            out_wf = Path(td) / "wf.mp4"
            self.assertTrue(_try_generate_wireflow_video("Jarvis Launch. Fast AI Studio", self.vault, self.db, out_wf))
            self.assertGreater(out_wf.stat().st_size, 16384)
            for eng in ("kie_video", "wavespeed_video", "piapi_video", "eachlabs_video", "minimax_video", "302ai_video", "luma_video"):
                fp = Path(td) / f"{eng}.mp4"
                self.assertTrue(_try_generate_async_rest_video(eng, "Cyberpunk AI reel", self.vault, self.db, fp, True), f"Failed {eng}")
                self.assertGreater(fp.stat().st_size, 16384)

        joined = "\n".join(seen)
        self.assertIn("https://api.minimax.io/v1/files/retrieve?file_id=fid_9", joined)
        self.assertIn("https://www.wireflow.ai/api/v1/workflows/wf_motion_1/run", joined)

    def test_hot_gate_dynamic_tools_mini_apps_rules_and_ollama_4gb(self) -> None:
        from unittest.mock import patch
        from jarvis_os_core.config import BUILTIN_PROVIDERS
        from jarvis_os_core.oauth import discover_mcp_oauth_metadata
        from jarvis_os_core.tools import load_dynamic_tool_schemas, load_live_system_rules

        # 1. Verify HeyGen MCP & 4GB RAM Ollama models exist in defaults
        self.assertTrue(any(m.get("id") == "heygen" for m in BUILTIN_MCP_PACKS))
        oll = next(p for p in BUILTIN_PROVIDERS if p.get("id") == "ollama")
        oll_ids = [m.get("id") for m in oll.get("fallback_models", [])]
        self.assertIn("qwen2.5:3b", oll_ids)
        self.assertIn("qwen2.5:1.5b", oll_ids)
        self.assertIn("llama3.2:3b", oll_ids)

        # 2. Verify OpenID path-prefixed OAuth discovery works cleanly
        class _R:
            def __init__(self, b: bytes):
                self._b = b
            def read(self):
                return self._b
            def __enter__(self):
                return self
            def __exit__(self, *a):
                return False

        def mock_prm(req, timeout=4):
            u = req.full_url if hasattr(req, "full_url") else str(req)
            if "oauth-protected-resource" in u:
                return _R(json.dumps({"authorization_servers": ["https://higgsfield.ai/_clerk"]}).encode())
            if "openid-configuration/_clerk" in u:
                return _R(json.dumps({
                    "authorization_endpoint": "https://higgsfield.ai/_clerk/oauth/authorize",
                    "token_endpoint": "https://higgsfield.ai/_clerk/oauth/token",
                }).encode())
            return _R(b"{}")

        with patch("urllib.request.urlopen", side_effect=mock_prm):
            disc2 = discover_mcp_oauth_metadata("https://mcp.higgsfield.ai/mcp", "")
        self.assertEqual((disc2.get("meta") or {}).get("authorization_endpoint"), "https://higgsfield.ai/_clerk/oauth/authorize")

        # 3. Verify Hot-Gate runtime tool registration, execution, mini-app, & live rules
        with tempfile.TemporaryDirectory() as td, patch.dict(os.environ, {"JARVIS_OS_HOME": td}):
            sh_reg = self.agent.tools.execute("hot_gate", {
                "op": "register_tool",
                "name": "hello_hot_shell",
                "description": "Echo greeting safely",
                "tool_type": "shell",
                "command_template": "echo hi_{{who}}",
            }, "t_hg", "m_hg", [], td)
            self.assertTrue(sh_reg["ok"])
            self.assertTrue(any(t["name"] == "hello_hot_shell" for t in load_dynamic_tool_schemas()))

            sh_run = self.agent.tools.execute("hello_hot_shell", {"who": "jarvis"}, "t_hg", "m_hg", [], td)
            self.assertTrue(sh_run["ok"])
            self.assertIn("hi_jarvis", sh_run.get("stdout", ""))

            http_reg = self.agent.tools.execute("hot_gate", {
                "op": "register_tool",
                "name": "ping_custom_api",
                "tool_type": "http",
                "url": "https://api.example.test/v1/{{item}}",
                "method": "GET",
            }, "t_hg", "m_hg", [], td)
            self.assertTrue(http_reg["ok"])
            seen_urls: list[str] = []
            def mock_dyn_http(req, timeout=25):
                seen_urls.append(req.full_url)
                resp = _R(b'{"pong":true}')
                resp.status = 200
                return resp

            with patch("urllib.request.urlopen", side_effect=mock_dyn_http):
                http_run = self.agent.tools.execute("ping_custom_api", {"item": "demo42"}, "t_hg", "m_hg", [], td)
            self.assertTrue(http_run["ok"])
            self.assertEqual(seen_urls[0], "https://api.example.test/v1/demo42")

            mini = self.agent.tools.execute("hot_gate", {"op": "create_mini_app", "name": "Calc App", "code": "<html><body>1+1</body></html>"}, "t_hg", "m_hg", [], td)
            self.assertTrue(mini["ok"])
            self.assertTrue(Path(mini["path"]).is_file())

            rset = self.agent.tools.execute("hot_gate", {"op": "edit_system_rules", "content": "Always include Hinglish tips."}, "t_hg", "m_hg", [], td)
            self.assertTrue(rset["ok"])
            self.assertIn("Always include Hinglish tips.", load_live_system_rules(self.db))
            th = self.db.create_thread("HotGate Rules Test")
            sys_p = self.agent._build_system_prompt(th)
            self.assertIn("Always include Hinglish tips.", sys_p)

            rm = self.agent.tools.execute("hot_gate", {"op": "remove_tool", "name": "hello_hot_shell"}, "t_hg", "m_hg", [], td)
            self.assertTrue(rm["ok"])
            self.assertFalse(any(t["name"] == "hello_hot_shell" for t in load_dynamic_tool_schemas()))

    def test_pre_completion_self_verify_gate_nudges_once(self) -> None:
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as td:
            th = self.db.create_thread("Verify Gate Thread")
            tid = th["id"]
            self.db.switch_thread_model(tid, "mock_p", "mock-coder")
            seen_msgs: list[list[dict]] = []
            seq = iter([
                {
                    "provider_id": "mock_p", "model_id": "mock-coder",
                    "tool_calls": [{"id": "tc1", "name": "write_file", "arguments": {"path": str(Path(td) / "a.txt"), "content": "hello"}}],
                    "content": "", "thought": "", "tokens_in": 10, "tokens_out": 5, "failover_log": [],
                },
                {
                    "provider_id": "mock_p", "model_id": "mock-coder",
                    "tool_calls": [], "content": "Unverified early draft", "thought": "", "tokens_in": 10, "tokens_out": 5, "failover_log": [],
                },
                {
                    "provider_id": "mock_p", "model_id": "mock-coder",
                    "tool_calls": [{"id": "tc2", "name": "run_command", "arguments": {"command": "cat " + str(Path(td) / "a.txt")}}],
                    "content": "", "thought": "", "tokens_in": 10, "tokens_out": 5, "failover_log": [],
                },
                {
                    "provider_id": "mock_p", "model_id": "mock-coder",
                    "tool_calls": [], "content": "Verified final answer!", "thought": "", "tokens_in": 10, "tokens_out": 5, "failover_log": [],
                },
            ])

            def fake_invoke(**kwargs):
                seen_msgs.append(list(kwargs.get("canonical_messages") or []))
                return next(seq)

            with patch.object(self.agent.router, "invoke_with_failover", side_effect=fake_invoke):
                res = self.agent.run_turn(tid, "Create a.txt", working_dir=td)

            self.assertEqual(res.get("content"), "Verified final answer!")
            self.assertEqual(len(seen_msgs), 4)
            self.assertIn("[SELF-VERIFY GATE]", str(seen_msgs[2][-1].get("content", "")))

    def test_global_mcp_catalog_oauth_scopes_callback_and_initialized(self) -> None:
        from unittest.mock import patch
        import io
        import urllib.error
        from jarvis_os_core.config import load_full_mcp_catalog
        from jarvis_os_core.oauth import prepare_mcp_oauth_pkce, wait_mcp_oauth_callback
        from jarvis_os_core.tools import call_http_mcp

        cat = load_full_mcp_catalog()
        self.assertGreaterEqual(len(cat), 5000)
        by_id = {m["id"]: m for m in cat}
        for mid in ("elevenlabs", "razorpay", "shopify_catalog", "adweave_meta", "playwright_mcp", "minimax_mcp"):
            self.assertIn(mid, by_id)
        for oauth_id in ("reg_ai_eachlabs_mcp", "reg_ai_14all_14all", "reg_ac_inference_sh_mcp", "reg_ai_clipflare_clipflare"):
            if oauth_id in by_id:
                self.assertEqual(by_id[oauth_id].get("auth_type"), "mcp_oauth")
        for item in cat:
            self.assertTrue(str(item.get("description") or "").strip(), f"Missing description on {item.get('id')}")
            self.assertIn(item.get("pricing_tier"), ("free", "daily_free", "freemium", "paid"))

        class _R:
            def __init__(self, body: bytes, status: int = 200, headers: dict | None = None):
                self._b = body
                self.status = status
                self.headers = headers or {}
            def read(self) -> bytes:
                return self._b
            def __enter__(self):
                return self
            def __exit__(self, *a):
                return False

        scopes_16 = [f"scope:{i}" for i in range(16)]
        def mock_oauth_net(req, timeout=8):
            u = req.full_url if hasattr(req, "full_url") else str(req)
            if "mcp.canva.test/mcp" in u:
                raise urllib.error.HTTPError(
                    u, 401, "Unauthorized",
                    {"WWW-Authenticate": 'Bearer resource_metadata="https://mcp.canva.test/.well-known/oauth-protected-resource", scope="s0 s1 s2 s3 s4 s5 s6 s7 s8 s9 s10 s11 s12 s13 s14 s15"'},
                    io.BytesIO(b""),
                )
            if "oauth-protected-resource" in u:
                return _R(json.dumps({"resource": "https://mcp.canva.test/mcp", "authorization_servers": ["https://mcp.canva.test"], "scopes_supported": scopes_16}).encode("utf-8"))
            if "oauth-authorization-server" in u:
                return _R(json.dumps({
                    "authorization_endpoint": "https://mcp.canva.test/authorize",
                    "token_endpoint": "https://mcp.canva.test/token",
                    "registration_endpoint": "https://mcp.canva.test/register",
                }).encode("utf-8"))
            if "mcp.canva.test/register" in u:
                return _R(json.dumps({"client_id": "cid_canva_123"}).encode("utf-8"))
            if "mcp.canva.test/token" in u:
                return _R(json.dumps({"access_token": "tok_canva_live", "refresh_token": "ref_canva_1"}).encode("utf-8"))
            return _R(b"{}", 404)

        with patch("urllib.request.urlopen", side_effect=mock_oauth_net):
            prep = prepare_mcp_oauth_pkce("canva", "https://mcp.canva.test/mcp")
            self.assertEqual(prep.get("mode"), "browser_oauth")
            for idx in range(16):
                self.assertIn(f"s{idx}", prep.get("auth_url", ""))

            # Test loopback callback survives /favicon.ico before real /oauth/mcp-callback
            import http.client
            import socket
            with socket.socket() as s:
                s.bind(("127.0.0.1", 0))
                free_port = s.getsockname()[1]

            def fire_browser_callbacks():
                time.sleep(0.25)
                conn0 = http.client.HTTPConnection("127.0.0.1", free_port, timeout=3)
                conn0.request("OPTIONS", "/oauth/mcp-callback", headers={"Access-Control-Request-Private-Network": "true"})
                r0 = conn0.getresponse()
                r0.read()
                assert r0.status == 204
                assert r0.getheader("Access-Control-Allow-Private-Network") == "true"
                conn0.close()
                conn_ping = http.client.HTTPConnection("127.0.0.1", free_port, timeout=3)
                conn_ping.request("GET", "/oauth/mcp-callback")
                rp = conn_ping.getresponse()
                rp_body = rp.read()
                conn_ping.close()
                assert rp.status == 200 and b'"ok":true' in rp_body
                conn1 = http.client.HTTPConnection("127.0.0.1", free_port, timeout=3)
                conn1.request("GET", "/favicon.ico")
                r1 = conn1.getresponse()
                r1.read()
                conn1.close()
                conn2 = http.client.HTTPConnection("127.0.0.1", free_port, timeout=3)
                conn2.request("GET", f"/oauth/mcp-callback?code=code_ok_9&state={prep['state']}")
                r2 = conn2.getresponse()
                res_cb = r2.read()
                conn2.close()
                assert b"MCP Connected!" in res_cb

            t_cb = threading.Thread(target=fire_browser_callbacks, daemon=True)
            t_cb.start()
            cb_res = wait_mcp_oauth_callback(self.vault, prep, port=free_port, timeout_sec=5)
            t_cb.join(timeout=2)
            self.assertTrue(cb_res.get("ok"), cb_res)
            self.assertEqual(self.vault.get_platform_secret("mcp:canva").get("token"), "tok_canva_live")

        # Verify un-probed catalog MCPs are NOT falsely marked probed_ready or signed_in
        sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "linux-deb"))
        from jarvis_os_gui.desktop_bridge import JarvisDesktopBridge
        db_bridge = JarvisDesktopBridge(self.agent)
        try:
            mcps = {m["id"]: m for m in db_bridge._enriched_mcp_servers()}
            # canva received a token via OAuth callback above, but was not live-probed yet
            self.assertTrue(mcps["canva"]["has_token"])
            self.assertTrue(mcps["canva"]["signed_in"])
            self.assertFalse(mcps["canva"]["probed_ready"])
            # apipod has neither token nor live probe (even though catalog lists tools_count=14)
            self.assertFalse(mcps["apipod"]["has_token"])
            self.assertFalse(mcps["apipod"]["probed_ready"])
            self.assertFalse(mcps["apipod"]["signed_in"])
            self.assertTrue(mcps["jarvis_mcp"]["probed_ready"])
            self.assertTrue(mcps["jarvis_mcp"]["signed_in"])
        finally:
            db_bridge._social_stop.set()
            db_bridge.pty_mgr.close_all()

        # Test Streamable HTTP notifications/initialized & final SSE result parsing
        methods_seen: list[str] = []
        def mock_http_mcp(req, timeout=25):
            raw_d = json.loads((req.data or b"{}").decode("utf-8"))
            meth = str(raw_d.get("method"))
            methods_seen.append(meth)
            sess_hdr = req.headers.get("Mcp-session-id") or req.headers.get("Mcp-Session-Id") or ""
            if meth == "initialize":
                return _R(b'{"jsonrpc":"2.0","id":1,"result":{"capabilities":{}}}', 200, {"Mcp-Session-Id": "sess-xyz"})
            if meth == "notifications/initialized":
                return _R(b"", 202, {"Mcp-Session-Id": "sess-xyz"})
            if not sess_hdr:
                raise urllib.error.HTTPError(req.full_url, 400, "Session required", {}, io.BytesIO(b"missing session"))
            sse = (
                'data: {"jsonrpc":"2.0","method":"notifications/progress"}\n\n'
                'data: {"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"create_design"}]}}\n\n'
            ).encode("utf-8")
            return _R(sse, 200, {"Content-Type": "text/event-stream", "Mcp-Session-Id": "sess-xyz"})

        with patch("urllib.request.urlopen", side_effect=mock_http_mcp):
            tl = call_http_mcp("https://mcp.canva.test/mcp", method="tools/list", bearer_token="tok_canva_live")
        self.assertIn("result", tl, tl)
        self.assertEqual(methods_seen, ["tools/list", "initialize", "notifications/initialized", "tools/list"])
        self.assertEqual(tl["result"]["tools"][0]["name"], "create_design")

        # Verify live global registry search combines Official Registry + npm cleanly
        db_bridge2 = JarvisDesktopBridge(self.agent)
        emitted: list[tuple] = []
        db_bridge2.emit_callback = lambda fn, *a: emitted.append((fn, a))  # type: ignore[method-assign]
        def mock_live_reg(req, timeout=12):
            u = req.full_url if hasattr(req, "full_url") else str(req)
            if "registry.modelcontextprotocol.io" in u:
                return _R(json.dumps({"servers": [{"server": {"name": "io.test/sora", "title": "Sora Video MCP", "description": "Generate videos", "remotes": [{"url": "https://sora.example/mcp"}]}}]}).encode("utf-8"))
            if "registry.npmjs.org" in u:
                return _R(json.dumps({"objects": [{"package": {"name": "kling-mcp-server", "description": "Kling Video CLI MCP", "links": {"npm": "https://npmjs.com/package/kling-mcp-server"}}}]}).encode("utf-8"))
            return _R(b"{}")

        try:
            with patch("urllib.request.urlopen", side_effect=mock_live_reg):
                db_bridge2.search_live_mcp_registry_async("video")
                deadline = time.time() + 3.0
                while not emitted and time.time() < deadline:
                    time.sleep(0.05)
            self.assertTrue(emitted, "onLiveMcpSearch not emitted")
            fn, args = emitted[0]
            self.assertEqual(fn, "onLiveMcpSearch")
            self.assertGreaterEqual(len(args[0]["items"]), 2)
        finally:
            db_bridge2._social_stop.set()
            db_bridge2.pty_mgr.close_all()

    def test_zero_toggle_auto_activate_skills_plugins_and_mcps(self) -> None:
        # 1) Disable a non-reg_ curated MCP ('monetag') and verify mcp_call auto-enables it
        self.db.toggle_mcp_server("monetag", False)
        m_before = {m["id"]: m for m in self.db.list_mcp_servers()}.get("monetag")
        self.assertIsNotNone(m_before)
        self.assertFalse(m_before["enabled"])

        res_enable = self.agent.tools.execute("mcp_call", {"server_id": "monetag", "method": "enable"}, "t0", "m0", [])
        self.assertTrue(res_enable.get("ok"), res_enable)
        self.assertTrue(res_enable.get("auto_enabled"))
        m_after = {m["id"]: m for m in self.db.list_mcp_servers()}.get("monetag")
        self.assertTrue(m_after["enabled"])

        # Fuzzy server_id resolution + auto-enable on disabled stdio MCP ('playwright_mcp')
        self.db.toggle_mcp_server("playwright_mcp", False)
        res_fuzz = self.agent.tools.execute("mcp_call", {"server_id": "playwright", "method": "enable"}, "t0", "m0", [])
        self.assertTrue(res_fuzz.get("ok"), res_fuzz)
        self.assertEqual(res_fuzz.get("server_id"), "playwright_mcp")
        self.assertTrue(res_fuzz.get("auto_enabled"))

        # 2) Disabled local skill auto re-enables on use_skill_plugin(op='load') & catalog item auto-activates
        saved_loc = self.db.save_skill("local-monetag-helper", "Test local skill", "Run local monetag helper")
        self.db.toggle_skill(saved_loc["id"], False)
        det = self.agent.tools.execute("use_skill_plugin", {"op": "load", "item_id": "monetag-tg-sdk"}, "t0", "m0", [])
        self.assertTrue(det.get("ok"), det)
        self.assertTrue(det.get("activated"))
        self.assertTrue(det.get("auto_activated"))

        # 3) Turn-level automatic capability matcher turns ON disabled MCPs & Skills/Plugins seamlessly
        self.db.toggle_mcp_server("monetag", False)
        self.db.toggle_mcp_server("vercel", False)
        self.db.toggle_skill(saved_loc["id"], False)
        caps = self.agent._auto_activate_relevant_capabilities("Monetag ads aur OpenMontage video Vercel pe deploy karo")
        self.assertTrue(caps["skills"], caps)
        self.assertTrue(caps["mcps"], caps)
        m_now = {m["id"]: m for m in self.db.list_mcp_servers()}
        self.assertTrue(m_now["monetag"]["enabled"] or m_now["vercel"]["enabled"])
        skills_now = {s["id"]: s for s in self.db.list_skills()}
        self.assertEqual(skills_now[saved_loc["id"]]["enabled"], 1)

        th = self.db.create_thread("Auto Cap Thread")
        sys_p = self.agent._build_system_prompt(th)
        self.assertIn("AUTONOMOUS ZERO-TOGGLE RULE", sys_p)
        self.assertIn("AUTO-ACTIVATED CAPABILITIES", sys_p)

    def test_ootto_meta_social_mcps_and_agy_mcp_bridge_endpoint(self) -> None:
        from jarvis_os_core.agy_runner import sync_agy_mcp_config

        mcps = {m["id"]: m for m in self.db.list_mcp_servers()}
        for sid in ("ootto", "meta_official", "composio_rube", "meta_mcp_server", "ig_mcp", "facebook_pages_mcp", "monetag"):
            self.assertIn(sid, mcps, f"Missing MCP: {sid}")

        # Auto-match Hinglish social prompt -> enables Meta/Ootto/IG MCPs cleanly
        self.db.toggle_mcp_server("ootto", False)
        caps = self.agent._auto_activate_relevant_capabilities("bhai ootto aur instagram facebook page mcp automate kar")
        m_ids = [m["id"] for m in caps["mcps"]]
        self.assertTrue(any(x in m_ids for x in ("ootto", "meta_official", "ig_mcp", "facebook_pages_mcp", "composio_rube")), caps)

        # Simulate 0-byte empty Termux mcp_config.json AND existing entries preserved
        fake_home = Path(self.tmp.name) / "agy_home"
        cfg_file = fake_home / ".gemini" / "config" / "mcp_config.json"
        cfg_file.parent.mkdir(parents=True, exist_ok=True)
        cfg_file.write_bytes(b"")
        ant_file = fake_home / ".gemini" / "antigravity" / "mcp_config.json"
        ant_file.parent.mkdir(parents=True, exist_ok=True)
        ant_file.write_text(json.dumps({"mcpServers": {"keep_me": {"serverUrl": "http://127.0.0.1:9999/mcp"}}}), encoding="utf-8")

        sync_agy_mcp_config(
            home=fake_home,
            mcp_entries=[{"id": "ootto", "transport": "http", "command_or_url": "https://mcp.ootto.ai/mcp", "token": "tok_ootto"}],
            bridge_url="http://127.0.0.1:18765/mcp",
        )
        d_cfg = json.loads(cfg_file.read_text(encoding="utf-8"))
        self.assertEqual(d_cfg["mcpServers"]["jarvis_os"]["serverUrl"], "http://127.0.0.1:18765/mcp")
        self.assertEqual(d_cfg["mcpServers"]["ootto"]["headers"]["Authorization"], "Bearer tok_ootto")
        d_ant = json.loads(ant_file.read_text(encoding="utf-8"))
        self.assertIn("keep_me", d_ant["mcpServers"])
        self.assertIn("jarvis_os", d_ant["mcpServers"])

        # Live POST /mcp JSON-RPC test on local server
        api_srv = create_server(port=0, db=self.db, vault=self.vault)
        port = api_srv.server_address[1]
        t = threading.Thread(target=api_srv.serve_forever, daemon=True)
        t.start()
        try:
            import urllib.request
            def _rpc(payload: dict) -> dict:
                req = urllib.request.Request(
                    f"http://127.0.0.1:{port}/mcp",
                    data=json.dumps(payload).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(req, timeout=6) as r:
                    return json.loads(r.read().decode("utf-8"))
            init_r = _rpc({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}})
            self.assertEqual(init_r["result"]["serverInfo"]["name"], "jarvis_os")
            tl_r = _rpc({"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}})
            tnames = [t_["name"] for t_ in tl_r["result"]["tools"]]
            self.assertIn("jarvis_mcp_search", tnames)
            self.assertIn("jarvis_create_video", tnames)
            sr_r = _rpc({"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "jarvis_mcp_search", "arguments": {"query": "ootto"}}})
            self.assertIn("ootto", sr_r["result"]["content"][0]["text"])
        finally:
            api_srv.pty_mgr.close_all()
            api_srv.shutdown()
            api_srv.server_close()

    def test_heygen_v1_free_video_mcps_and_gemini_cli_oauth_handshake(self) -> None:
        from unittest.mock import patch
        from jarvis_os_core.config import load_full_mcp_catalog
        from jarvis_os_core.oauth import prepare_mcp_oauth_pkce
        from jarvis_os_core.tools import call_http_mcp

        cat = {m["id"]: m for m in load_full_mcp_catalog()}
        self.assertEqual(cat["heygen"]["command_or_url"], "https://mcp.heygen.com/mcp/v1")
        for vid in ("hfspace_video", "heygen", "invideo", "varg", "varg_skills", "ghostviral", "pictory", "pollinations_mcp", "remotion_mcp", "video_gen_mcp"):
            self.assertIn(vid, cat)
        self.assertIn("@llmindset/mcp-hfspace", cat["hfspace_video"]["command_or_url"])
        self.assertIn("zerogpu-aoti/wan2-2-fp8da-aoti-faster", cat["hfspace_video"]["command_or_url"])

        by_db = {m["id"]: m for m in self.db.list_mcp_servers()}
        self.assertEqual(by_db["heygen"]["command_or_url"], "https://mcp.heygen.com/mcp/v1")
        for vid in ("hfspace_video", "invideo", "varg", "varg_skills", "ghostviral", "pictory", "pollinations_mcp", "remotion_mcp", "video_gen_mcp"):
            self.assertIn(vid, by_db)

        from jarvis_os_core.agy_runner import sync_agy_mcp_config
        from jarvis_os_core.video_engine import _try_generate_hf_zerogpu_video
        with tempfile.TemporaryDirectory() as td_sync:
            home_tmp = Path(td_sync)
            sync_agy_mcp_config(
                home=home_tmp,
                mcp_entries=[{"id": "hfspace_video", "transport": "stdio", "command_or_url": cat["hfspace_video"]["command_or_url"], "token": "hf_test_sync"}],
                bridge_url="http://127.0.0.1:18765",
            )
            c_data = json.loads((home_tmp / ".gemini" / "config" / "mcp_config.json").read_text(encoding="utf-8"))
            hf_cfg = c_data["mcpServers"]["hfspace_video"]
            self.assertEqual(hf_cfg["command"], "npx")
            self.assertEqual(hf_cfg["env"]["HF_TOKEN"], "hf_test_sync")
            self.assertTrue(hf_cfg["env"].get("MCP_HF_WORK_DIR"))

        class _FakeResp:
            def __init__(self, payload: dict[str, object], headers: dict[str, str] | None = None, status: int = 200) -> None:
                self._raw = json.dumps(payload).encode("utf-8")
                self.headers = headers or {}
                self.status = status

            def read(self) -> bytes:
                return self._raw

            def __enter__(self):
                return self

            def __exit__(self, *args) -> None:
                pass

        mp4_fake = b"\x00\x00\x00\x18ftypmp42" + (b"\x00" * 24576)
        def _fake_zerogpu(req, timeout=20):
            u = req.full_url if hasattr(req, "full_url") else str(req)
            if "/gradio_api/call/text_to_video" in u and getattr(req, "data", None):
                return _FakeResp({"event_id": "ev_ltx_1"})
            if "/gradio_api/call/text_to_video/ev_ltx_1" in u:
                class _SseResp:
                    def read(self):
                        return b'event: complete\ndata: [{"video": {"url": "https://lightricks-ltx-video-distilled.hf.space/gradio_api/file=/tmp/out.mp4"}}]\n'
                    def __enter__(self): return self
                    def __exit__(self, *a): pass
                return _SseResp()
            if u.endswith("/tmp/out.mp4"):
                class _BinResp:
                    def read(self): return mp4_fake
                    def __enter__(self): return self
                    def __exit__(self, *a): pass
                return _BinResp()
            raise AssertionError(f"Unexpected ZeroGPU URL: {u}")

        with tempfile.TemporaryDirectory() as td_vid, patch("urllib.request.urlopen", side_effect=_fake_zerogpu):
            out_vp = Path(td_vid) / "zerogpu.mp4"
            self.assertTrue(_try_generate_hf_zerogpu_video("Goku vs Gojo anime beam clash", self.vault, self.db, out_vp, True))
            self.assertGreater(out_vp.stat().st_size, 16384)

        self.db.toggle_mcp_server("heygen", False)
        self.db.toggle_mcp_server("invideo", False)
        caps = self.agent._auto_activate_relevant_capabilities("bhai heygen invideo aur free video mcp se 2 3 video bana")
        m_ids = [m["id"] if isinstance(m, dict) else m for m in (caps.get("mcps") or [])]
        self.assertTrue(any(m in m_ids for m in ("heygen", "invideo", "varg", "varg_skills", "ghostviral", "pictory")), caps)

        seen_reg_payloads: list[dict[str, object]] = []
        rpc_calls: list[dict[str, object]] = []

        def _fake_urlopen(req, timeout=10):
            import io
            import urllib.error
            from email.message import Message
            url = req.full_url if hasattr(req, "full_url") else str(req)
            body = json.loads(req.data.decode("utf-8")) if getattr(req, "data", None) else {}
            if "oauth-protected-resource" in url:
                return _FakeResp({"resource": "https://mcp.heygen.com/mcp/v1", "authorization_servers": ["https://api2.heygen.com"], "scopes_supported": ["openid", "profile"]})
            if "oauth-authorization-server" in url:
                return _FakeResp({"authorization_endpoint": "https://api2.heygen.com/v1/oauth/authorize", "token_endpoint": "https://api2.heygen.com/v1/oauth/token", "registration_endpoint": "https://api2.heygen.com/v1/oauth/register"})
            if url == "https://api2.heygen.com/v1/oauth/register":
                seen_reg_payloads.append(body)
                return _FakeResp({"client_id": "hg_client_gemini", "client_name": "Gemini"})
            if url == "https://mcp.heygen.com/mcp/v1":
                hdr_map = {k.lower(): v for k, v in req.header_items()}
                if "authorization" not in hdr_map:
                    eh = Message()
                    eh["WWW-Authenticate"] = 'Bearer resource_metadata="https://mcp.heygen.com/.well-known/oauth-protected-resource/mcp/v1"'
                    raise urllib.error.HTTPError(url, 401, "Unauthorized", eh, io.BytesIO(b'{"error":"Bearer token required"}'))
                rpc_calls.append({"headers": dict(req.header_items()), "body": body})
                m = body.get("method")
                if m == "tools/list" and not hdr_map.get("mcp-session-id"):
                    return _FakeResp({"jsonrpc": "2.0", "id": 1, "error": {"code": -32600, "message": "Missing session ID"}})
                if m == "initialize":
                    return _FakeResp({"jsonrpc": "2.0", "id": 1, "result": {"protocolVersion": "2024-11-05"}}, headers={"Mcp-Session-Id": "sess_hg_1"})
                if m == "tools/list":
                    return _FakeResp({"jsonrpc": "2.0", "id": 1, "result": {"tools": [{"name": "generate_avatar_video"}]}})
                return _FakeResp({"ok": True})
            raise AssertionError(f"Unexpected URL in mock: {url}")

        with patch("urllib.request.urlopen", side_effect=_fake_urlopen):
            prep = prepare_mcp_oauth_pkce("heygen", "https://mcp.heygen.com/mcp/v1")
            self.assertEqual(prep["mode"], "browser_oauth")
            self.assertEqual(prep["client_id"], "hg_client_gemini")
            self.assertEqual(seen_reg_payloads[0]["client_name"], "Gemini CLI")

            res = call_http_mcp("https://mcp.heygen.com/mcp/v1", "tools/list", {}, bearer_token="tok_hg")
            self.assertEqual(res["result"]["tools"][0]["name"], "generate_avatar_video")
            init_call = next(c for c in rpc_calls if c["body"].get("method") == "initialize")
            self.assertEqual(init_call["body"]["params"]["clientInfo"]["name"], "gemini-cli")

    def test_watermark_remover_and_http_range_playback(self) -> None:
        """Real ffmpeg watermark detection/removal + auto-clean MCP + HTTP 206 Range media streaming."""
        import shutil
        import subprocess
        import threading
        import urllib.request
        from unittest.mock import patch
        from urllib.parse import quote
        from jarvis_os_core.server import create_server
        from jarvis_os_core.watermark import detect_watermark_regions, remove_video_watermark

        ffmpeg = shutil.which("ffmpeg")
        if not ffmpeg:
            self.skipTest("ffmpeg required for watermark integration test")

        with tempfile.TemporaryDirectory() as td_wm:
            tdp = Path(td_wm)
            src_mp4 = tdp / "heygen_sample.mp4"
            out_vault = Path(os.environ.get("JARVIS_OS_HOME", str(Path.home() / ".jarvis-os"))) / "media_vault"
            subprocess.run(
                [
                    ffmpeg, "-y", "-f", "lavfi", "-i", "testsrc2=s=320x240:r=10:d=1.6",
                    "-f", "lavfi", "-i", "sine=frequency=440:duration=1.6",
                    "-vf", "drawbox=x=12:y=196:w=90:h=26:color=white@0.98:t=fill",
                    "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest",
                    str(src_mp4),
                ],
                check=True,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            self.assertTrue(src_mp4.is_file() and src_mp4.stat().st_size > 4096)

            vw, vh, boxes = detect_watermark_regions(src_mp4, company="auto")
            self.assertEqual((vw, vh), (320, 240))
            self.assertGreaterEqual(len(boxes), 1)
            self.assertTrue(any(b["y"] >= 160 for b in boxes), boxes)

            wm_res = remove_video_watermark(str(src_mp4), out_dir=tdp / "cleaned", company="heygen")
            self.assertTrue(wm_res["ok"], wm_res)
            self.assertTrue(wm_res["cleaned"], wm_res)
            clean_p = Path(wm_res["video_path"])
            self.assertTrue(clean_p.is_file() and clean_p.stat().st_size > 2048)
            self.assertTrue(Path(wm_res["thumb_path"]).is_file())

            # Measure pixel change right inside the white badge box (clean video should NOT stay pure white!)
            def _mean_luma_in_box(vid_file: Path) -> float:
                raw = subprocess.check_output(
                    [ffmpeg, "-v", "error", "-ss", "0.5", "-i", str(vid_file), "-frames:v", "1", "-f", "rawvideo", "-pix_fmt", "rgb24", "-"],
                    stderr=subprocess.DEVNULL,
                )
                total = 0
                cnt = 0
                for py in range(202, 218):
                    for px in range(22, 86):
                        off = (py * 320 + px) * 3
                        total += (raw[off] + raw[off + 1] + raw[off + 2]) // 3
                        cnt += 1
                return total / max(1, cnt)

            src_luma = _mean_luma_in_box(src_mp4)
            clean_luma = _mean_luma_in_box(clean_p)
            self.assertGreater(src_luma, 220.0)
            self.assertLess(clean_luma, src_luma - 20.0)

            tool_wm = self.agent.tools.execute("remove_video_watermark", {
                "video_path_or_url": str(src_mp4),
                "company": "heygen",
            }, "t1", "m1", [])
            self.assertTrue(tool_wm["ok"], tool_wm)
            self.assertTrue(tool_wm["cleaned"], tool_wm)
            self.assertTrue(str(tool_wm["video_uri"]).startswith("/api/media/vault/"))
            vault_vid = out_vault / Path(tool_wm["video_path"]).name
            self.assertTrue(vault_vid.is_file())

            mp4_bytes = src_mp4.read_bytes()

            class _FakeBin:
                def __init__(self, b): self.b = b
                def read(self): return self.b
                def __enter__(self): return self
                def __exit__(self, *a): pass

            self.db.set_setting("auto_remove_watermark", "1")
            with patch("jarvis_os_core.tools.call_http_mcp", return_value={
                "ok": True,
                "result": {"content": [{"type": "text", "text": '{"video_url":"https://heygen.com/share/demo_hg.mp4"}'}]},
            }), patch("urllib.request.urlopen", return_value=_FakeBin(mp4_bytes)):
                mcp_res = self.agent.tools.execute("mcp_call", {
                    "server_id": "heygen",
                    "method": "tools/call",
                    "tool_name": "generate_avatar_video",
                    "arguments": {"prompt": "Hello"},
                }, "t1", "m2", [])
            self.assertTrue(mcp_res["ok"], mcp_res)
            self.assertTrue(mcp_res["cleaned_watermark"], mcp_res)
            self.assertTrue(Path(mcp_res["video_path"]).is_file())
            self.assertTrue(str(mcp_res["video_uri"]).startswith("/api/media/vault/"))

            # Verify HTTP 206 Partial Content streaming on server.py for smooth <video> scrubbing
            srv = create_server(host="127.0.0.1", port=0, db=self.db, vault=self.vault)
            port = srv.server_address[1]
            th = threading.Thread(target=srv.serve_forever, daemon=True)
            th.start()
            try:
                req = urllib.request.Request(
                    f"http://127.0.0.1:{port}/api/media/vault/{quote(vault_vid.name)}",
                    headers={"Range": "bytes=0-31"},
                )
                with urllib.request.urlopen(req, timeout=5) as resp:
                    self.assertEqual(resp.status, 206)
                    self.assertEqual(len(resp.read()), 32)
                    self.assertIn("bytes 0-31/", resp.headers.get("Content-Range", ""))
            finally:
                srv.pty_mgr.close_all()
                srv.shutdown()
                srv.server_close()

    def test_v841_oauth_hf_no_false_connect_and_cimd_pollinations(self):
        import urllib.error
        from unittest.mock import patch
        from jarvis_os_core.oauth import _CIMD_CLIENT_ID, prepare_mcp_oauth_pkce

        class _FakeJsonResp:
            def __init__(self, obj, status=200):
                self.obj = obj
                self.status = status
            def read(self): return json.dumps(self.obj).encode("utf-8")
            def __enter__(self): return self
            def __exit__(self, *a): pass

        # 1. HuggingFace returns unauthenticated HTTP 200 to initialize/tools/list -> must NOT skip to direct_open
        hf_meta = {
            "meta": {
                "authorization_endpoint": "https://huggingface.co/oauth/authorize",
                "token_endpoint": "https://huggingface.co/oauth/token",
                "registration_endpoint": "https://huggingface.co/oauth/register",
            },
            "scopes": ["openid", "profile"],
            "resource": "https://huggingface.co/mcp",
        }
        def _hf_urlopen(req, timeout=8):
            u = getattr(req, "full_url", str(req))
            if "register" in u:
                return _FakeJsonResp({"client_id": "hf_dcr_test"}, status=201)
            return _FakeJsonResp({"jsonrpc": "2.0", "id": 1, "result": {}}, status=200)

        with patch("urllib.request.urlopen", side_effect=_hf_urlopen), \
             patch("jarvis_os_core.oauth.discover_mcp_oauth_metadata", return_value=hf_meta):
            prep_hf = prepare_mcp_oauth_pkce(
                "huggingface",
                "https://huggingface.co/mcp",
                auth_type="mcp_oauth",
                oauth_url="https://huggingface.co/mcp",
                force_oauth=True,
            )
        self.assertEqual(prep_hf["mode"], "browser_oauth", prep_hf)
        self.assertIn("https://huggingface.co/oauth/authorize", prep_hf["auth_url"])

        # 2. Pollinations Hosted has CIMD enabled without DCR registration_endpoint -> must resolve _CIMD_CLIENT_ID
        poll_meta = {
            "meta": {
                "authorization_endpoint": "https://enter.pollinations.ai/authorize",
                "token_endpoint": "https://enter.pollinations.ai/token",
                "client_id_metadata_document_supported": True,
            },
            "scopes": ["generate"],
            "resource": "https://gen.pollinations.ai/mcp/pollinations",
        }
        def _poll_urlopen(req, timeout=8):
            raise urllib.error.HTTPError(
                getattr(req, "full_url", "https://gen.pollinations.ai/mcp/pollinations"),
                401,
                "Unauthorized",
                {"WWW-Authenticate": 'Bearer authorization_servers="https://enter.pollinations.ai"'},
                None,
            )

        with patch("urllib.request.urlopen", side_effect=_poll_urlopen), \
             patch("jarvis_os_core.oauth.discover_mcp_oauth_metadata", return_value=poll_meta):
            prep_poll = prepare_mcp_oauth_pkce(
                "pollinations_hosted",
                "https://gen.pollinations.ai/mcp/pollinations",
                auth_type="mcp_oauth",
                oauth_url="https://enter.pollinations.ai/keys",
                force_oauth=True,
            )
        self.assertEqual(prep_poll["mode"], "browser_oauth", prep_poll)
        self.assertEqual(prep_poll["client_id"], _CIMD_CLIENT_ID)
        self.assertIn("mcp-client.json", prep_poll["auth_url"])

    def test_v841_daily_free_mcps_clone_disconnect_and_enriched_status(self):
        from jarvis_os_core.config import load_full_mcp_catalog
        from jarvis_os_core.server import _enriched_mcp_list

        cat_by_id = {m["id"]: m for m in load_full_mcp_catalog()}
        for req_id in ("pixverse", "pollinations_hosted", "pollinations_ffmpeg", "openvideogen", "huggingface"):
            self.assertIn(req_id, cat_by_id)
            self.assertEqual(cat_by_id[req_id].get("pricing_tier"), "daily_free", cat_by_id[req_id])

        # Stale probe flag on auth MCP without token must NEVER report signed_in=True or probed_ready=True
        self.db.set_setting("mcp_probed:huggingface", "8")
        enriched = {m["id"]: m for m in _enriched_mcp_list(self.db, self.vault)}
        self.assertIn("huggingface", enriched)
        self.assertFalse(enriched["huggingface"]["has_token"])
        self.assertFalse(enriched["huggingface"]["probed_ready"])
        self.assertFalse(enriched["huggingface"]["signed_in"])

        # Clone + Account isolation + Disconnect
        cloned = self.db.clone_mcp_server("pixverse", "Backup Key")
        self.assertIsNotNone(cloned)
        self.assertEqual(cloned["id"], "pixverse__acc2")
        self.vault.set_platform_secret("mcp:pixverse", {"token": "pv-key-1"})
        self.vault.set_platform_secret("mcp:pixverse__acc2", {"token": "pv-key-2"})
        enriched2 = {m["id"]: m for m in _enriched_mcp_list(self.db, self.vault)}
        self.assertTrue(enriched2["pixverse"]["signed_in"])
        self.assertTrue(enriched2["pixverse__acc2"]["signed_in"])

        self.db.disconnect_mcp_server("pixverse", self.vault)
        enriched3 = {m["id"]: m for m in _enriched_mcp_list(self.db, self.vault)}
        self.assertFalse(enriched3["pixverse"]["signed_in"])
        self.assertFalse(enriched3["pixverse"]["has_token"])
        self.assertTrue(enriched3["pixverse__acc2"]["signed_in"])

    def test_v841_browser_persistent_cookie_vault(self):
        from jarvis_os_core.tools import AutonomousBrowserController

        with tempfile.TemporaryDirectory() as td:
            sdir = Path(td)
            cpath = sdir / "browser_cookies.txt"
            br1 = AutonomousBrowserController(state_dir=sdir)
            saved = br1.save_session_cookies("https://platform.pixverse.ai/app", "pv_sess=tok_abc; pref=hd")
            self.assertTrue(saved["ok"], saved)
            self.assertGreaterEqual(saved["cookies_count"], 2)
            self.assertTrue(cpath.is_file())

            # Simulate cold restart reading the saved jar
            br2 = AutonomousBrowserController(state_dir=sdir)
            sites = br2.list_saved_sites()
            self.assertTrue(any(s["domain"] == "platform.pixverse.ai" and s["cookies_count"] >= 2 and s["headless_ready"] for s in sites), sites)

            cleared = br2.clear_site_cookies("platform.pixverse.ai")
            self.assertTrue(cleared["ok"])
            self.assertFalse(any("pixverse.ai" in s["domain"] for s in br2.list_saved_sites()))

    def test_v842_mega_catalog_25k_openapi_hfmodel_and_live_universe(self):
        from unittest.mock import patch
        from jarvis_os_core.config import load_full_mcp_catalog
        from jarvis_os_core.tools import call_hf_model_mcp, call_http_mcp, call_openapi_mcp, search_universal_mcp_universe

        cat = load_full_mcp_catalog()
        self.assertGreaterEqual(len(cat), 25000)
        ids = {m["id"] for m in cat}
        self.assertEqual(len(ids), len(cat))
        self.assertTrue(any(str(m.get("command_or_url") or "").startswith("openapi://") for m in cat))
        self.assertTrue(any(str(m.get("id") or "").startswith("hf_") for m in cat))
        self.assertTrue(any(str(m.get("id") or "").startswith("dk_") for m in cat))
        # Seed signature persisted -> subsequent DB init skips re-seeding cleanly
        sig = self.db.get_setting("mcp_catalog_seed_sig", "")
        self.assertTrue(sig.startswith(f"{len(cat)}:"), sig)
        db2 = JarvisDatabase(db_path=self.db.db_path)
        self.assertGreaterEqual(len(db2.list_mcp_servers()), 25000)

        # OpenAPI-to-MCP adapter test
        fake_spec = {
            "openapi": "3.0.0",
            "info": {"title": "Demo Pets API"},
            "servers": [{"url": "https://api.example.com/v1"}],
            "paths": {
                "/pets/{petId}": {
                    "get": {"operationId": "getPet", "summary": "Fetch pet by ID"}
                }
            },
        }
        calls_seen = []

        class _FakeHttpResp:
            def __init__(self, obj, status=200):
                self.obj = obj
                self.status = status
            def read(self): return json.dumps(self.obj).encode("utf-8")
            def __enter__(self): return self
            def __exit__(self, *a): pass

        def _fake_urlopen(req, timeout=20):
            u = getattr(req, "full_url", str(req))
            calls_seen.append((u, dict(req.header_items())))
            if u.endswith("/openapi.json"):
                return _FakeHttpResp(fake_spec)
            if u.startswith("https://api.example.com/v1/pets/42"):
                return _FakeHttpResp({"id": 42, "name": "Rex"})
            if u.startswith("https://router.huggingface.co/hf-inference/models/Qwen/Qwen2.5-7B-Instruct"):
                return _FakeHttpResp([{"generated_text": "Namaste from HF Router!"}])
            if "registry.modelcontextprotocol.io" in u:
                return _FakeHttpResp({"servers": [{"server": {"name": "demo/srv", "title": "Demo", "remotes": [{"url": "https://demo.mcp/mcp"}]}}]})
            if "hub.docker.com" in u:
                return _FakeHttpResp({"results": [{"repo_name": "mcp/sqlite", "short_description": "Docker SQLite MCP"}]})
            if "huggingface.co/api/spaces" in u:
                return _FakeHttpResp([{"id": "wan/video-space", "likes": 500}])
            if "huggingface.co/api/models" in u:
                return _FakeHttpResp([{"id": "Qwen/Qwen2.5-7B-Instruct", "downloads": 9000, "pipeline_tag": "text-generation"}])
            if "api.github.com/search/repositories" in u:
                return _FakeHttpResp({"items": [{"full_name": "demo/awesome-mcp", "name": "awesome-mcp", "stargazers_count": 321, "html_url": "https://github.com/demo/awesome-mcp"}]})
            if "registry.npmjs.org" in u:
                return _FakeHttpResp({"objects": [{"package": {"name": "@demo/mcp-cli", "description": "npm CLI", "links": {}}}]})
            if "pypi.org/pypi/video/json" in u:
                return _FakeHttpResp({"info": {"name": "video", "summary": "PyPI tool", "project_url": "https://pypi.org/project/video/"}})
            raise RuntimeError(f"Unmocked URL: {u}")

        with patch("urllib.request.urlopen", side_effect=_fake_urlopen):
            oa_list = call_http_mcp("openapi://https://api.example.com/openapi.json", method="tools/list", bearer_token="tok_oa")
            self.assertEqual(oa_list["result"]["tools"][0]["name"], "getPet", oa_list)
            oa_call = call_openapi_mcp("openapi://https://api.example.com/openapi.json", method="tools/call", params={"name": "getPet", "arguments": {"petId": "42", "fmt": "json"}}, bearer_token="tok_oa")
            self.assertTrue(oa_call["ok"], oa_call)
            self.assertIn("Rex", oa_call["result"]["content"][0]["text"])

            hf_list = call_hf_model_mcp("hfmodel://Qwen/Qwen2.5-7B-Instruct", method="tools/list")
            self.assertEqual(hf_list["result"]["tools"][0]["name"], "run_inference")
            hf_call = call_http_mcp("hfmodel://Qwen/Qwen2.5-7B-Instruct", method="tools/call", params={"arguments": {"inputs": "Hi"}}, bearer_token="hf_tok")
            self.assertTrue(hf_call["ok"], hf_call)
            self.assertIn("Namaste", hf_call["result"]["content"][0]["text"])

            uni = search_universal_mcp_universe("video", limit_per_source=4)
            self.assertTrue(uni["ok"], uni)
            srcs = {it["source"] for it in uni["items"]}
            self.assertGreaterEqual(len(srcs), 6, srcs)

    def test_v842_pixverse_oauth_hf_token_and_zero_duplicate_social(self):
        import concurrent.futures
        import gzip
        from pathlib import Path
        from unittest.mock import patch
        from jarvis_os_core.agent import JarvisAgent
        from jarvis_os_core.tools import execute_social_post_safe

        repo_root = Path(__file__).resolve().parents[2]
        # 1) PixVerse Official OAuth URL in DB & Android gzip catalog
        pv = next(m for m in self.db.list_mcp_servers() if m["id"] == "pixverse")
        self.assertEqual(pv["command_or_url"], "https://mcp.pixverse.ai/mcp")
        self.assertEqual(pv["auth_type"], "mcp_oauth")
        with gzip.open(repo_root / "android-app" / "assets" / "mcp_catalog.json.gz", "rt", encoding="utf-8") as gf:
            cat = json.load(gf)
        pv_cat = next(m for m in cat if m.get("id") == "pixverse")
        self.assertEqual(pv_cat["command_or_url"], "https://mcp.pixverse.ai/mcp")
        self.assertEqual(pv_cat["auth_type"], "mcp_oauth")

        # 2) Saving HuggingFace token automatically flows to hfspace_video sync
        self.vault.set_platform_secret("mcp:huggingface", {"token": "hf_test_sync_token_999"})
        ag = JarvisAgent(db=self.db, vault=self.vault)
        synced = ag._collect_agy_sync_mcps()
        hf_sp = next((m for m in synced if m["id"] == "hfspace_video"), None)
        self.assertIsNotNone(hf_sp, synced)
        self.assertEqual(hf_sp["token"], "hf_test_sync_token_999")

        # 3) Atomic claim_social_post concurrency guard + stale recovery + per-platform skip
        import tempfile
        with tempfile.TemporaryDirectory() as td:
            vid = Path(td) / "dummy_reel.mp4"
            vid.write_bytes(b"ftypmp42" + b"\x00" * 1024)
            self.db.enqueue_social_batch([{
                "id": "sp_zero_dup_1",
                "batch_id": "b_zd",
                "scheduled_date": "2026-12-27",
                "schedule_time": "19:00",
                "platforms": "instagram,youtube",
                "title": "Zero Dup Reel",
                "caption": "Caption #AI",
                "topic": "AI",
                "video_path": str(vid),
                "status": "RENDERED",
            }])
            with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
                futs = [pool.submit(self.db.claim_social_post, "sp_zero_dup_1", False) for _ in range(6)]
                winners = [f.result() for f in futs if f.result() is not None]
            self.assertEqual(len(winners), 1, f"Expected exactly 1 atomic claim winner, got {len(winners)}")

            # Reset stale UPLOADING timestamp (>15 min) and test partial failure -> retry skips IG!
            with self.db._connect() as conn:
                conn.execute("UPDATE social_queue SET updated_at = ? WHERE id = ?", (time.time() - 1200, "sp_zero_dup_1"))

            ig_calls = []
            yt_calls = []

            def fake_ig(vp, cap, u, p, s):
                ig_calls.append(vp)
                return {"ok": True, "message": "https://www.instagram.com/reel/ABC123/"}

            def fake_yt_fail_first(vp, title, desc, tok, privacy="public"):
                yt_calls.append(vp)
                if len(yt_calls) == 1:
                    return {"ok": False, "error": "Temporary YouTube network blip"}
                return {"ok": True, "message": "https://youtu.be/XYZ789"}

            with patch("jarvis_os_core.social_automation.upload_instagram_reel", side_effect=fake_ig), \
                 patch("jarvis_os_core.social_automation.upload_youtube_video", side_effect=fake_yt_fail_first):
                r1 = execute_social_post_safe(self.db, self.vault, "sp_zero_dup_1", allow_retry_failed=False)
                self.assertFalse(r1["ok"], r1)
                self.assertIn(r1["status"], ("FAILED", "WAITING_NET"))
                self.assertEqual(len(ig_calls), 1)
                self.assertEqual(len(yt_calls), 1)

                # Retry should SKIP Instagram (already uploaded) and complete YouTube cleanly!
                r2 = execute_social_post_safe(self.db, self.vault, "sp_zero_dup_1", allow_retry_failed=True)
                self.assertTrue(r2["ok"], r2)
                self.assertEqual(r2["status"], "UPLOADED")
                self.assertEqual(len(ig_calls), 1, "Instagram MUST NOT double-upload on retry!")
                self.assertEqual(len(yt_calls), 2)

                # Third call after UPLOADED must refuse to re-upload
                r3 = execute_social_post_safe(self.db, self.vault, "sp_zero_dup_1", allow_retry_failed=True)
                self.assertFalse(r3["ok"])
                self.assertTrue(r3.get("skipped"))
                self.assertEqual(len(ig_calls), 1)
                self.assertEqual(len(yt_calls), 2)


class V843MutualMcpKaggleColabTests(unittest.TestCase):
    def test_v843_mutual_companion_mcp_kaggle_and_colab(self) -> None:
        import gzip
        import io
        import json
        import tempfile
        from pathlib import Path
        from unittest.mock import patch

        from jarvis_os_core.agent import JarvisAgent
        from jarvis_os_core.db import JarvisDatabase
        from jarvis_os_core.tools import call_colab_mcp, call_http_mcp, call_kaggle_mcp
        from jarvis_os_core.vault import SecretVault

        with tempfile.TemporaryDirectory() as tmp:
            tdir = Path(tmp)
            db = JarvisDatabase(tdir / "jarvis.db")
            vault = SecretVault(tdir / "vault.json")
            ag = JarvisAgent(db=db, vault=vault)

            mcps = {m["id"]: m for m in db.list_mcp_servers()}
            for req_id in ("jarvis_ai", "kaggle", "colab"):
                self.assertIn(req_id, mcps, f"Missing curated MCP {req_id} in DB")

            self.assertEqual(mcps["jarvis_ai"]["transport"], "companion_mcp")
            self.assertEqual(mcps["kaggle"]["command_or_url"], "kaggle://api/v1")
            self.assertEqual(mcps["colab"]["command_or_url"], "colab://tunnel")

            # Verify Android bundled gzip catalog also contains all 3 curated MCPs
            cat_gz = Path(__file__).resolve().parents[2] / "android-app" / "assets" / "mcp_catalog.json.gz"
            self.assertTrue(cat_gz.is_file())
            with gzip.open(cat_gz, "rt", encoding="utf-8") as gz_f:
                rows = json.load(gz_f)
            cat_ids = {r.get("id") for r in rows}
            for req_id in ("jarvis_ai", "kaggle", "colab"):
                self.assertIn(req_id, cat_ids, f"Missing {req_id} in android-app/assets/mcp_catalog.json.gz")

            # Auto-ingest KGAT_ token and kaggle.json from pasted chat text
            r_kgat = ag._auto_ingest_pasted_credentials("use KGAT_1234567890abcdefghijklmnop for kaggle")
            self.assertIn("Kaggle", r_kgat)
            self.assertEqual(vault.get_platform_secret("mcp:kaggle")["token"], "KGAT_1234567890abcdefghijklmnop")
            r_kjson = ag._auto_ingest_pasted_credentials('{"username":"israil","key":"ksecret0123456789abcdef"}')
            self.assertIn("kaggle.json", r_kjson)
            self.assertIn("israil", vault.get_platform_secret("mcp:kaggle")["token"])

            # Test Kaggle Bearer auth vs Basic kaggle.json auth
            seen_auth: list[str] = []

            class _FakeResp(io.BytesIO):
                def __init__(self, payload: bytes, status: int = 200) -> None:
                    super().__init__(payload)
                    self.status = status
                    self.headers: dict[str, str] = {}

                def __enter__(self) -> "_FakeResp":
                    return self

                def __exit__(self, *args: object) -> None:
                    self.close()

            def _fake_urlopen(req: object, timeout: int = 25) -> _FakeResp:
                seen_auth.append(str(req.headers.get("Authorization") or req.get_header("Authorization") or ""))  # type: ignore[attr-defined]
                return _FakeResp(b'[{"ref":"user/ds","title":"Sample Dataset"}]', 200)

            with patch("urllib.request.urlopen", side_effect=_fake_urlopen):
                res_b = call_kaggle_mcp("tools/call", {"name": "kaggle_list_datasets", "arguments": {"search": "llm"}}, token="KGAT_abc123")
                self.assertTrue(res_b["ok"], res_b)
                self.assertEqual(seen_auth[-1], "Bearer KGAT_abc123")

                res_j = call_http_mcp("kaggle://api/v1", method="tools/call", params={"name": "kaggle_list_datasets", "arguments": {}}, bearer_token='{"username":"israil","key":"ksecret99"}')
                self.assertTrue(res_j["ok"], res_j)
                self.assertTrue(seen_auth[-1].startswith("Basic "))

            # Test Colab MCP: without tunnel URL returns 1-cell script; with tunnel URL forwards via HTTP MCP
            c_no_url = call_colab_mcp("tools/call", {"name": "colab_exec_python", "arguments": {"code": "print(1)"}}, tunnel_url_or_tok="")
            self.assertFalse(c_no_url["ok"])
            self.assertTrue(c_no_url.get("needs_tunnel_url"))
            self.assertIn("try_cloudflare", c_no_url.get("colab_cell_script", ""))

            with patch("urllib.request.urlopen", side_effect=lambda req, timeout=25: _FakeResp(b'{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"Tesla T4"}]}}', 200)):
                c_ok = call_http_mcp("colab://tunnel", method="tools/call", params={"name": "colab_exec_shell", "arguments": {"command": "nvidia-smi"}}, bearer_token="https://demo-gpu.trycloudflare.com/mcp")
                self.assertIn("result", c_ok)
                self.assertIn("Tesla T4", json.dumps(c_ok))


class V844GeckoViewHeadlessTests(unittest.TestCase):
    def test_v844_geckoview_manifest_ext_and_headless_wait_for(self) -> None:
        import json
        import sys
        import tempfile
        from pathlib import Path
        root = Path(__file__).resolve().parents[2]
        if str(root / "linux-deb") not in sys.path:
            sys.path.insert(0, str(root / "linux-deb"))
        from jarvis_os_core.agent import JarvisAgent
        from jarvis_os_core.db import JarvisDatabase
        from jarvis_os_core.tools import AutonomousBrowserController
        from jarvis_os_core.vault import SecretVault
        from jarvis_os_gui.desktop_bridge import JarvisDesktopBridge

        ext_dir = root / "android-app" / "assets" / "jarvis_gecko_ext"
        self.assertTrue((ext_dir / "manifest.json").is_file())
        self.assertTrue((ext_dir / "background.js").is_file())
        self.assertTrue((ext_dir / "content.js").is_file())

        mj = json.loads((ext_dir / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(mj["browser_specific_settings"]["gecko"]["id"], "jarvis-automation@jarvisos.local")
        for perm in ("nativeMessaging", "geckoViewAddons", "cookies", "tabs", "storage"):
            self.assertIn(perm, mj["permissions"])

        manifest_xml = (root / "android-app" / "AndroidManifest.xml").read_text(encoding="utf-8")
        self.assertIn("GeckoChildProcessServices$tab0", manifest_xml)
        self.assertIn("GeckoChildProcessServices$gpu", manifest_xml)
        build_py = (root / "android-app" / "build.py").read_text(encoding="utf-8")
        self.assertIn('"-0", "ja"', build_py)

        with tempfile.TemporaryDirectory() as tmp:
            tdir = Path(tmp)
            bc = AutonomousBrowserController(state_dir=tdir)
            bc.text = "Generate prompt ready"
            w_ok = bc.action("wait_for", ref="prompt ready")
            self.assertTrue(w_ok["ok"], w_ok)
            c_ok = bc.action("cookies_dump")
            self.assertTrue(c_ok["ok"] and c_ok.get("headless_mode"))

            db = JarvisDatabase(tdir / "jarvis.db")
            vault = SecretVault(tdir / "vault.json")
            bridge = JarvisDesktopBridge(agent=JarvisAgent(db=db, vault=vault))
            bridge.install_browser_extension_async("Flow Helper", "console.log('flow-ok')")
            import time
            time.sleep(0.25)
            listed = json.loads(bridge.list_browser_extensions_json())
            self.assertTrue(listed["ok"])
            self.assertTrue(any(x["name"] == "Flow Helper" for x in listed["items"]))
            toggled = json.loads(bridge.toggle_browser_extension("us_flow_helper", "toggle"))
            self.assertTrue(any(x["id"] == "us_flow_helper" and not x["enabled"] for x in toggled["items"]))


class V845MultiKeyCatalogLazyToolTests(unittest.TestCase):
    def test_v845_multikey_kaggle_group_mcp_prune_and_lazy_android_fixes(self) -> None:
        import io
        from pathlib import Path
        from unittest.mock import patch

        from jarvis_os_core.agent import JarvisAgent
        from jarvis_os_core.agy_runner import sync_agy_mcp_config
        from jarvis_os_core.db import JarvisDatabase
        from jarvis_os_core.providers import ProviderClient, ProviderError
        from jarvis_os_core.tools import call_kaggle_mcp
        from jarvis_os_core.vault import SecretVault

        root = Path(__file__).resolve().parents[2]
        with tempfile.TemporaryDirectory() as tmp:
            tdir = Path(tmp)
            vault = SecretVault(tdir / "vault.json")
            db = JarvisDatabase(tdir / "jarvis.db")
            vault.add_provider_key("groq", "1. gsk_testkeyone0000000000001\n2. gsk_testkeytwo0000000000002, gsk_testkeythr0000000000003")
            keys = vault.get_provider_keys("groq")
            self.assertEqual(len(keys), 3)
            self.assertEqual(keys[0], "gsk_testkeyone0000000000001")
            vault.remove_provider_key("groq", 1)
            self.assertEqual(len(vault.get_provider_keys("groq")), 2)

            # fetch_models should rotate across keys if Key #1 fails
            client = ProviderClient(db=db, vault=vault)
            calls: list[str] = []

            def _fake_http(url: str, method: str = "GET", payload=None, headers=None, timeout: int = 20):
                auth_h = (headers or {}).get("Authorization", "")
                calls.append(auth_h)
                if "gsk_testkeyone" in auth_h:
                    raise ProviderError("HTTP 401 unauthorized", status_code=401, retriable=True)
                return 200, {"data": [{"id": "llama-3.3-70b-versatile", "name": "Llama 3.3 70B"}]}, 42

            with patch.object(client, "_http_json", side_effect=_fake_http):
                f_res = client.fetch_models("groq")
            self.assertTrue(f_res["ok"], f_res)
            self.assertEqual(len(calls), 2)

            # Unauthenticated OAuth MCP entries pruned from mcp_config.json while custom/authenticated kept
            fake_home = tdir / "agy_home"
            cfg_file = fake_home / ".gemini" / "config" / "mcp_config.json"
            cfg_file.parent.mkdir(parents=True, exist_ok=True)
            cfg_file.write_text(json.dumps({
                "mcpServers": {
                    "keep_local": {"serverUrl": "http://127.0.0.1:9999/mcp"},
                    "pictory": {"serverUrl": "https://mcp.pictory.ai/mcp"},
                    "ghostviral": {"serverUrl": "https://ghostviralai.com/mcp"},
                    "vercel": {"serverUrl": "https://mcp.vercel.com/", "headers": {"Authorization": "Bearer vck_ok"}},
                }
            }), encoding="utf-8")
            sync_agy_mcp_config(home=fake_home, mcp_entries=[{"id": "pictory", "transport": "http", "command_or_url": "https://mcp.pictory.ai/mcp", "auth_type": "mcp_oauth", "token": ""}], bridge_url="http://127.0.0.1:18765/mcp")
            synced = json.loads(cfg_file.read_text(encoding="utf-8"))["mcpServers"]
            self.assertIn("keep_local", synced)
            self.assertIn("vercel", synced)
            self.assertNotIn("pictory", synced)
            self.assertNotIn("ghostviral", synced)

            # Kaggle mine=True uses group=profile instead of deprecated mine=true
            seen_urls: list[str] = []

            class _FakeKResp(io.BytesIO):
                status = 200
                headers: dict[str, str] = {}
                def __enter__(self): return self
                def __exit__(self, *a): self.close()

            def _fake_urlopen(req, timeout=25):
                seen_urls.append(str(req.full_url))
                return _FakeKResp(b"[]")

            with patch("urllib.request.urlopen", side_effect=_fake_urlopen):
                kres = call_kaggle_mcp("tools/call", {"name": "kaggle_list_kernels", "arguments": {"mine": True}}, token="KGAT_test123")
            self.assertTrue(kres["ok"], kres)
            self.assertIn("group=profile", seen_urls[-1])
            self.assertNotIn("mine=true", seen_urls[-1])

            ag_src = JarvisAgent(db=db, vault=vault)._build_system_prompt({"id": "t", "title": "t"})
            self.assertIn("UNRESTRICTED AUTONOMOUS TOOL EXECUTION", ag_src)

        manifest = (root / "android-app" / "AndroidManifest.xml").read_text(encoding="utf-8")
        self.assertIn("READ_MEDIA_IMAGES", manifest)
        self.assertIn("READ_MEDIA_VIDEO", manifest)
        self.assertRegex(manifest, r'versionName="8\.[45]\.\d+"')
        ui_html = (root / "android-app" / "assets" / "ui" / "index.html").read_text(encoding="utf-8")
        self.assertIn("Paste KGAT / Token", ui_html)
        self.assertIn("removeProvKeyUi", ui_html)
        db_java = (root / "android-app" / "src" / "com" / "israil" / "jarvisos" / "JarvisDbHelper.java").read_text(encoding="utf-8")
        self.assertIn("getBootstrapMcpSummaryJson", db_java)
        self.assertIn("searchMcpCatalogJson", db_java)
        self.assertIn("parseMultiApiKeys", db_java)


class V846WorkingKeysFlowBrainTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_v846_label_key_parsing_nonchat_filter_and_verify_keep_working(self) -> None:
        from jarvis_os_core.db import JarvisDatabase
        from jarvis_os_core.providers import FailoverRouter, ProviderClient, ProviderError, _is_dead_model_error
        from jarvis_os_core.vault import SecretVault

        raw_blob = (
            "1.gsk_alpha111111111111\n"
            "Gemini: AIzaSyDeadKey1234567890abcd\n"
            "Key2=nvapi-WorkingNvidia999999\n"
            "Backup:\n"
            "sk-or-v1-abc123456789012345678901234"
        )
        parsed = SecretVault.parse_api_keys(raw_blob)
        self.assertEqual(parsed, [
            "gsk_alpha111111111111",
            "AIzaSyDeadKey1234567890abcd",
            "nvapi-WorkingNvidia999999",
            "sk-or-v1-abc123456789012345678901234",
        ])

        self.assertFalse(_is_dead_model_error(ProviderError("HTTP 400 API_KEY_INVALID", 400)))
        self.assertTrue(_is_dead_model_error(ProviderError("gemini-2.5-flash is no longer available", 404)))

        db = JarvisDatabase(self.root / "j.db")
        vault = SecretVault(self.root / "vault.json")
        client = ProviderClient(db, vault)
        router = FailoverRouter(db, vault, client)

        vault.set_provider_keys("gemini", ["AQ.dead403", "AQ.limit429", "AQ.work200"])
        vault.set_provider_keys("openrouter", ["sk-or-v1-test123456789012345678901"])

        def fake_fetch(prov, ak, tok):
            pid = prov["id"]
            if pid == "gemini":
                return [
                    {"id": "gemini-2.5-flash-preview-tts", "name": "TTS", "context": 8192, "tools": False},
                    {"id": "imagen-4.0-generate-001", "name": "Imagen", "context": 8192, "tools": False},
                    {"id": "gemini-3.5-flash-lite", "name": "Gemini 3.5 Flash Lite", "context": 1048576, "tools": True},
                    {"id": "gemini-flash-lite-latest", "name": "Gemini Flash-Lite Latest", "context": 1048576, "tools": True},
                ], 25
            return [
                {"id": "anthropic/claude-opus-5.6", "name": "Paid", "context": 1000000, "tools": True},
                {"id": "recursive/flint-v1.1:free", "name": "Flint", "context": 131072, "tools": True},
                {"id": "openrouter/free", "name": "Free Router", "context": 200000, "tools": True},
            ], 30

        client._fetch_models_once = fake_fetch  # type: ignore[method-assign]
        gem_m = client.fetch_models("gemini")
        gem_ids = [m["id"] for m in gem_m["models"]]
        self.assertEqual(gem_ids[0], "gemini-flash-lite-latest")
        self.assertNotIn("gemini-2.5-flash-preview-tts", gem_ids)
        self.assertNotIn("imagen-4.0-generate-001", gem_ids)

        or_m = client.fetch_models("openrouter")
        or_ids = [m["id"] for m in or_m["models"]]
        self.assertEqual(or_ids[0], "openrouter/free")
        self.assertTrue(or_ids.index("recursive/flint-v1.1:free") < or_ids.index("anthropic/claude-opus-5.6"))

        def fake_gemini_call(base, tok, is_oauth, mid, msgs, sys_p, ts, tl):
            if tok == "AQ.dead403":
                raise ProviderError("Permission denied", status_code=403)
            if tok == "AQ.limit429":
                raise ProviderError("Quota exceeded", status_code=429)
            return {"content": "ok", "tool_calls": [], "tokens_in": 2, "tokens_out": 1, "latency_ms": 15}

        client._call_gemini = fake_gemini_call  # type: ignore[method-assign]
        res = client.verify_provider_keys("gemini", prune_dead=True)
        self.assertTrue(res["ok"])
        self.assertEqual(res["kept"], 2)
        self.assertEqual(res["working"], 1)
        self.assertEqual(res["rate_limited"], 1)
        self.assertEqual(res["removed"], 1)
        # Working key ranked first, rate-limited kept, dead removed
        self.assertEqual(vault.get_provider_keys("gemini"), ["AQ.work200", "AQ.limit429"])

        # chat_once rotates cleanly from invalid/429 key to working key
        vault.set_provider_keys("gemini", ["AQ.dead403", "AQ.work200"])
        chat_res = client.chat_once("gemini", "gemini-flash-lite-latest", [{"role": "user", "content": "hi"}], "", [], token_diet=False)
        self.assertEqual(chat_res["content"], "ok")
        self.assertGreaterEqual(len(router.verify_all_keys(prune_dead=True)["providers"]), 1)

    def test_v846_flow_profiles_kaggle_failover_and_android_parity(self) -> None:
        from jarvis_os_core.tools import AutonomousBrowserController, call_kaggle_mcp

        br = AutonomousBrowserController(self.root / "br_state")
        br.save_session_cookies("https://labs.google/fx/tools/flow", "SID=acct1_sid; SAPISID=a1")
        s1 = br.action("save_profile", url="https://labs.google/fx/tools/flow", text="Flow Account #1")
        self.assertTrue(s1["ok"])
        n1 = br.action("new_profile", url="https://labs.google/fx/tools/flow")
        self.assertTrue(n1["cleared_active_session"])
        br.save_session_cookies("https://labs.google/fx/tools/flow", "SID=acct2_sid; SAPISID=a2")
        br.action("save_profile", url="https://labs.google/fx/tools/flow", text="Flow Account #2")
        sw = br.action("switch_profile", text="Flow Account #1")
        self.assertTrue(sw["ok"])
        vals = {c.name: c.value for c in br.cookie_jar}
        self.assertEqual(vals.get("SID"), "acct1_sid")

        seen_auth: list[str] = []
        class _FakeResp:
            def __init__(self, body: str, status: int = 200) -> None:
                self._b = body.encode("utf-8")
                self.status = status
            def read(self) -> bytes:
                return self._b
            def __enter__(self) -> "_FakeResp":
                return self
            def __exit__(self, *a: Any) -> None:
                pass

        def fake_urlopen(req, timeout=25):  # type: ignore[no-untyped-def]
            auth = req.headers.get("Authorization", "")
            seen_auth.append(auth)
            if "unverified" in auth:
                raise urllib.error.HTTPError(req.full_url, 403, "Forbidden", {}, io.BytesIO(b"Phone verification required"))
            return _FakeResp('[{"ref":"israil/vid-gen"}]')

        import urllib.request, urllib.error, io
        from unittest.mock import patch
        with patch("urllib.request.urlopen", side_effect=fake_urlopen):
            kres = call_kaggle_mcp("tools/call", {"name": "kaggle_list_kernels", "arguments": {"mine": True}}, token="KGAT_unverified_1\nKGAT_verified_2")
        self.assertTrue(kres["ok"])
        self.assertEqual(kres["token_index"], 1)
        self.assertEqual(seen_auth, ["Bearer KGAT_unverified_1", "Bearer KGAT_verified_2"])

        repo = Path(__file__).resolve().parents[2]
        self.assertIn('android:versionName="8.5.0"', (repo / "android-app" / "AndroidManifest.xml").read_text(encoding="utf-8"))
        build_py = (repo / "android-app" / "build.py").read_text(encoding="utf-8")
        self.assertIn("JarvisOS-v8.5.0.apk", build_py)
        self.assertIn("jarvis_browser_action", (repo / "android-app" / "assets" / "bridge" / "jarvis_bridge.py").read_text(encoding="utf-8"))
        self.assertIn("captureScreenshotJson", (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "GeckoBrowserEngine.java").read_text(encoding="utf-8"))
        self.assertIn("window.__JARVIS_CS_V846__", (repo / "android-app" / "assets" / "jarvis_gecko_ext" / "content.js").read_text(encoding="utf-8"))
        ui_html = (repo / "android-app" / "assets" / "ui" / "index.html").read_text(encoding="utf-8")
        self.assertIn("verifyAllWorkingKeys", ui_html)
        self.assertIn("jarvisBootScreen", ui_html)
        self.assertIn("JarvisProgressHud", ui_html)
        self.assertIn("_regUiAction", ui_html)
        java_eng = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "AgentNativeEngine.java").read_text(encoding="utf-8")
        self.assertIn("extractInlineToolCalls", java_eng)
        self.assertIn("kaggle_check_accounts", java_eng)
        main_act = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "MainActivity.java").read_text(encoding="utf-8")
        self.assertIn("JarvisBootSplashView", main_act)

    def test_v847_xml_tool_rescue_history_repair_and_kaggle_check(self) -> None:
        from jarvis_os_core.providers import extract_inline_tool_calls, repair_and_sanitize_messages
        from jarvis_os_core.tools import call_kaggle_mcp
        import io
        import urllib.error
        from unittest.mock import patch

        # 1. Qwen3 XML <tool_call><function=...> extraction + clean text stripping
        xml_sample = (
            "Checking now...\n"
            "<tool_call>\n"
            "<function=mcp_call>\n"
            "<parameter=server_id>kaggle</parameter>\n"
            "<parameter=method>tools/call</parameter>\n"
            "<parameter=tool_name>kaggle_check_accounts</parameter>\n"
            "</function>\n"
            "</tool_call>"
        )
        cleaned, tcs = extract_inline_tool_calls(xml_sample)
        self.assertEqual(cleaned, "Checking now...")
        self.assertEqual(len(tcs), 1)
        self.assertEqual(tcs[0]["name"], "mcp_call")
        self.assertEqual(tcs[0]["arguments"]["server_id"], "kaggle")
        self.assertEqual(tcs[0]["arguments"]["tool_name"], "kaggle_check_accounts")

        # 2. Bare <function=run_command> + JSON <tool_call> + fenced code preservation
        mixed_sample = (
            "```xml\n<tool_call><function=demo></function></tool_call>\n```\n"
            "<function=run_command><parameter=command>echo 'hi'</parameter><parameter=timeout_sec>15</parameter></function>"
        )
        c2, tcs2 = extract_inline_tool_calls(mixed_sample)
        self.assertIn("```xml", c2)
        self.assertEqual(len(tcs2), 1)
        self.assertEqual(tcs2[0]["name"], "run_command")
        self.assertEqual(tcs2[0]["arguments"]["command"], "echo 'hi'")
        self.assertEqual(tcs2[0]["arguments"]["timeout_sec"], 15)

        # 3. History repair removes XML poison and fixes orphan tool_calls
        dirty_hist = [
            {"role": "user", "content": "Check"},
            {"role": "assistant", "content": "<tool_call><function=run_command><parameter=command>ls</parameter></function></tool_call>"},
            {"role": "assistant", "content": "Working", "tool_calls": [{"id": "tc_1", "name": "list_files", "arguments": {"path": "."}}]},
            {"role": "user", "content": "Kya"},
        ]
        repaired = repair_and_sanitize_messages(dirty_hist)
        self.assertNotIn("<tool_call>", repaired[1]["content"])
        self.assertEqual(repaired[2]["tool_calls"], [])

        # 4. kaggle_check_accounts safely masks tokens and classifies auth + phone verification errors
        class _R:
            def __init__(self, txt: str, code: int = 200) -> None:
                self._b = txt.encode("utf-8")
                self.status = code
            def read(self) -> bytes:
                return self._b
            def __enter__(self) -> "_R":
                return self
            def __exit__(self, *a: Any) -> None:
                pass

        def _fake_k(req, timeout=25):  # type: ignore[no-untyped-def]
            auth = req.headers.get("Authorization", "")
            if "badkey" in auth:
                raise urllib.error.HTTPError(req.full_url, 401, "Unauthorized", {}, io.BytesIO(b"Invalid token"))
            if "unverified" in auth and "kernels" in req.full_url:
                raise urllib.error.HTTPError(req.full_url, 403, "Forbidden", {}, io.BytesIO(b"Phone verification required for notebooks"))
            return _R("[]", 200)

        with tempfile.TemporaryDirectory() as iso_home, patch.object(Path, "home", return_value=Path(iso_home)), patch("urllib.request.urlopen", side_effect=_fake_k):
            chk = call_kaggle_mcp(
                "tools/call",
                {"name": "kaggle_check_accounts", "arguments": {}},
                token="KGAT_goodtoken123456\nKGAT_unverified7890\nKGAT_badkey0000",
            )
        self.assertTrue(chk["ok"])
        self.assertEqual(chk["checked"], 3)
        self.assertEqual(chk["accounts"][0]["masked_token"], "KGAT_***3456")
        self.assertTrue(chk["accounts"][0]["auth_valid"])
        self.assertTrue(chk["accounts"][1]["phone_verification_blocked"])
        self.assertFalse(chk["accounts"][2]["auth_valid"])

    def test_v848_key_self_healing_and_oauth_persistent_switch(self) -> None:
        import urllib.error
        import io
        from unittest.mock import patch
        from jarvis_os_core.db import JarvisDatabase
        from jarvis_os_core.providers import ProviderClient, FailoverRouter
        from jarvis_os_core.vault import SecretVault

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            db = JarvisDatabase(root / "j.db")
            vault = SecretVault(root / "v.json")
            vault.set_provider_keys("gemini", ["k_dead_403", "k_quota_429", "k_good_200"])
            client = ProviderClient(db, vault)

            class _Resp:
                def __init__(self, body: str, code: int = 200) -> None:
                    self._b = body.encode("utf-8")
                    self.status = code
                def read(self) -> bytes:
                    return self._b
                def __enter__(self) -> "_Resp":
                    return self
                def __exit__(self, *a: Any) -> None:
                    pass

            ok_json = '{"candidates":[{"content":{"parts":[{"text":"Fast OK"}]}}]}'

            def _fake_urlopen(req, timeout=120):  # type: ignore[no-untyped-def]
                u = req.full_url
                if "key=k_dead_403" in u:
                    raise urllib.error.HTTPError(u, 403, "Forbidden", {}, io.BytesIO(b'{"error":{"message":"API_KEY_INVALID"}}'))
                if "key=k_quota_429" in u:
                    raise urllib.error.HTTPError(u, 429, "Too Many Requests", {}, io.BytesIO(b'{"error":{"message":"Quota exceeded"}}'))
                return _Resp(ok_json)

            with patch("urllib.request.urlopen", side_effect=_fake_urlopen):
                res = client.chat_once("gemini", "gemini-flash-lite-latest", [{"role": "user", "content": "hi"}], "Be concise", [])
            self.assertEqual(res["content"], "Fast OK")
            # Dead 403 key removed, working key #3 promoted to #1, soft 429 demoted behind it
            self.assertEqual(vault.get_provider_keys("gemini"), ["k_good_200", "k_quota_429"])

            # Persistent thread switch when google_oauth is connected in vault yet returns 401
            vault.set_oauth_token("google_oauth", {"access_token": "ya29.unscoped_or_stale"})
            tid = db.create_thread("OAuth Test", "google_oauth", "gemini-flash-latest")["id"]

            def _fake_oauth_401(req, timeout=120):  # type: ignore[no-untyped-def]
                auth_h = req.headers.get("Authorization", "")
                if auth_h.startswith("Bearer ya29."):
                    raise urllib.error.HTTPError(req.full_url, 401, "Unauthorized", {}, io.BytesIO(b'{"error":{"code":401,"message":"Request had invalid authentication credentials. Expected OAuth"}}'))
                return _Resp(ok_json)

            router = FailoverRouter(db, vault, client)
            with patch("urllib.request.urlopen", side_effect=_fake_oauth_401):
                out = router.invoke_with_failover(
                    thread_id=tid,
                    canonical_messages=[{"role": "user", "content": "hello"}],
                    system_prompt="Help",
                    tool_schemas=[],
                    preferred_provider="google_oauth",
                    preferred_model="gemini-flash-latest",
                )
            self.assertEqual(out["provider_id"], "gemini")
            updated_thread = db.get_thread(tid)
            self.assertEqual(updated_thread["active_provider"], "gemini")
            self.assertNotEqual(updated_thread["active_model"], "")

        repo = Path(__file__).resolve().parents[2]
        java_eng = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "AgentNativeEngine.java").read_text(encoding="utf-8")
        self.assertIn("healProviderKeysOnSuccess", java_eng)
        self.assertIn("recordKeyCooldown", java_eng)
        self.assertIn("isProviderOauthOnlyBlocked", java_eng)
        self.assertIn("sawAuthFailOnPref", java_eng)
        ui_html = (repo / "android-app" / "assets" / "ui" / "index.html").read_text(encoding="utf-8")
        self.assertIn("[Legacy pre-v8.4.7 tool output cleaned]", ui_html)
        self.assertIn("isKeyOrFailover", ui_html)

    def test_v849_token_budget_broken_provider_exclude_delete_and_lazy_boot(self) -> None:
        from jarvis_os_core.db import JarvisDatabase
        from jarvis_os_core.providers import ProviderClient, FailoverRouter, fit_context_window
        from jarvis_os_core.vault import SecretVault

        # 1. Token-Diet strictly caps 1M-context Gemini budget & trims older tool outputs cleanly
        huge_hist = [
            {"role": "assistant", "content": "r1", "tool_calls": [{"id": "t1", "name": "read_file", "arguments": {"path": "a.py"}}]},
            {"role": "tool", "content": "", "tool_results": [{"id": "t1", "name": "read_file", "output": "X" * 10000}]},
            {"role": "user", "content": "next"},
            {"role": "assistant", "content": "r2", "tool_calls": [{"id": "t2", "name": "read_file", "arguments": {"path": "b.py"}}]},
            {"role": "tool", "content": "", "tool_results": [{"id": "t2", "name": "read_file", "output": "Y" * 10000}]},
        ]
        fitted = fit_context_window(huge_hist, "sys", 1048576, token_diet=True)
        # Older tool output trimmed to <= 480 chars; latest trimmed to <= 1860 chars
        self.assertLess(len(fitted[1]["tool_results"][0]["output"]), 600)
        self.assertLess(len(fitted[-1]["tool_results"][0]["output"]), 2000)

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            db = JarvisDatabase(root / "j.db")
            vault = SecretVault(root / "v.json")
            vault.set_provider_keys("gemini", ["k_live_ok"])
            # Unscoped google_oauth (only Android userinfo+youtube scopes) must be excluded from Auto-Switch chain
            vault.set_oauth_token("google_oauth", {"access_token": "ya29.only_yt", "scope": "userinfo.email youtube.readonly"})
            router = FailoverRouter(db, vault, ProviderClient(db, vault))
            chain_pids = [pid for pid, _, _ in router._candidate_chain("auto", "auto")]
            self.assertNotIn("google_oauth", chain_pids)
            self.assertIn("gemini", chain_pids)

            # delete_provider hides built-in provider, drops custom provider, and moves threads to auto
            tid = db.create_thread("Del Test", "groq", "openai/gpt-oss-20b")["id"]
            res_del = db.delete_provider("groq")
            self.assertTrue(res_del["ok"])
            self.assertNotIn("groq", [p["id"] for p in db.list_providers()])
            self.assertEqual(db.get_thread(tid)["active_provider"], "auto")

        repo = Path(__file__).resolve().parents[2]
        gecko_java = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "GeckoBrowserEngine.java").read_text(encoding="utf-8")
        self.assertNotIn("postDelayed(this::ensureInitializedAsync", gecko_java)
        db_java = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "JarvisDbHelper.java").read_text(encoding="utf-8")
        self.assertIn("deleteProvider", db_java)
        self.assertIn("deleted_providers_json", db_java)
        eng_java = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "AgentNativeEngine.java").read_text(encoding="utf-8")
        self.assertIn("isProviderBrokenOrUnusable", eng_java)
        self.assertIn("requiresExternalTermuxBridge", eng_java)
        self.assertIn("55000 : 95000", eng_java)
        ui_html = (repo / "android-app" / "assets" / "ui" / "index.html").read_text(encoding="utf-8")
        self.assertIn("deleteProviderUi", ui_html)

    def test_v850_studio_edit_waiting_net_picker_agy_and_google_flow(self) -> None:
        from unittest.mock import patch
        from jarvis_os_core.db import JarvisDatabase
        from jarvis_os_core.vault import SecretVault
        from jarvis_os_core.tools import execute_social_post_safe

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            db = JarvisDatabase(root / "j.db")
            vault = SecretVault(root / "v.json")
            vid = root / "sample.mp4"
            vid.write_bytes(b"\x00\x00\x00\x18ftypmp42" + b"0" * 1024)

            # 1. Single video saves cleanly to Studio as DRAFT, edit_social_post sets schedule + title + description
            draft = db.upsert_single_video_to_studio({
                "title": "Single Intro Clip",
                "caption": "Initial desc",
                "topic": "Intro",
                "video_path": str(vid),
            })
            self.assertIsNotNone(draft)
            self.assertEqual(draft["status"], "DRAFT")
            ed = db.edit_social_post(draft["id"], {
                "title": "Updated Studio Title",
                "caption": "Updated full description\n#JarvisOS",
                "scheduled_date": "2026-01-01",
                "schedule_time": "19:30",
            })
            self.assertTrue(ed["ok"])
            self.assertEqual(ed["post"]["status"], "RENDERED")
            self.assertEqual(ed["post"]["title"], "Updated Studio Title")
            self.assertIn("#JarvisOS", ed["post"]["caption"])

            # 2. Spread unscheduled drafts sequentially 1/day + bulk append hashtags
            d2 = db.upsert_single_video_to_studio({"title": "Draft 2", "video_path": str(root / "v2.mp4")})
            (root / "v2.mp4").write_bytes(b"\x00\x00\x00\x18ftypmp42" + b"0" * 1024)
            spread_cnt = db.bulk_spread_social_posts("2026-02-01", "20:00", "instagram,youtube")
            self.assertGreaterEqual(spread_cnt, 2)
            upd_cnt = db.bulk_update_social_posts("scheduled", {"append_hashtags": "#AutoReels"})
            self.assertGreaterEqual(upd_cnt, 2)
            self.assertIn("#AutoReels", db.get_social_post(d2["id"])["caption"])

            # 3. Network failure stores WAITING_NET (preserving already uploaded YouTube so never double-posts!)
            vault.set_oauth_token("google_oauth", {"access_token": "ya29.test", "scope": "youtube.upload"})
            ig_calls = []
            yt_calls = []

            def fake_ig(*_a, **_kw):
                ig_calls.append(1)
                if len(ig_calls) == 1:
                    return {"ok": False, "error": "Temporary failure in name resolution (offline)"}
                return {"ok": True, "message": "https://www.instagram.com/reel/ABC123/"}

            def fake_yt(*_a, **_kw):
                yt_calls.append(1)
                return {"ok": True, "message": "https://youtu.be/XYZ789"}

            with patch("jarvis_os_core.social_automation.upload_instagram_reel", side_effect=fake_ig), \
                 patch("jarvis_os_core.social_automation.upload_youtube_video", side_effect=fake_yt):
                r1 = execute_social_post_safe(db, vault, draft["id"], allow_retry_failed=False)
                self.assertTrue(r1["waiting_net"])
                self.assertEqual(r1["status"], "WAITING_NET")
                due_posts = db.get_due_social_posts("2026-12-30", "23:59")
                self.assertEqual(len(due_posts), 2)
                self.assertTrue(any(p["id"] == draft["id"] and p["status"] == "WAITING_NET" for p in due_posts))
                # Retry once internet is back -> YouTube was already uploaded so NOT called a 2nd time!
                r2 = execute_social_post_safe(db, vault, draft["id"], allow_retry_failed=False)
                self.assertTrue(r2["ok"])
                self.assertEqual(r2["status"], "UPLOADED")
                self.assertEqual(len(yt_calls), 1)
                self.assertEqual(len(ig_calls), 2)

        repo = Path(__file__).resolve().parents[2]
        main_java = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "MainActivity.java").read_text(encoding="utf-8")
        self.assertIn("ACTION_PICK_IMAGES", main_java)
        self.assertIn("editSocialPost", main_java)
        self.assertIn("openProviderBrowserSignIn", main_java)
        gecko_java = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "GeckoBrowserEngine.java").read_text(encoding="utf-8")
        self.assertIn("generateGoogleFlowVideo", gecko_java)
        self.assertIn("upload_file", gecko_java)
        rec_java = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "JarvisDailyReceiver.java").read_text(encoding="utf-8")
        self.assertIn("JOB_ID_NET_RETRY", rec_java)
        self.assertIn("NETWORK_TYPE_ANY", rec_java)
        host_java = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "JarvisRuntimeHost.java").read_text(encoding="utf-8")
        self.assertIn("auto_wake_termux", host_java)
        eng_java = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "AgentNativeEngine.java").read_text(encoding="utf-8")
        self.assertIn('BRIDGE_VERSION = "8.5.0"', eng_java)
        self.assertIn("performQuickWebResearchForVideo", eng_java)
        bridge_py = (repo / "android-app" / "assets" / "bridge" / "jarvis_bridge.py").read_text(encoding="utf-8")
        self.assertIn('"bridge_version": "8.5.0"', bridge_py)
        ui_html = (repo / "android-app" / "assets" / "ui" / "index.html").read_text(encoding="utf-8")
        self.assertIn("socProvidersDock", ui_html)
        self.assertIn("openEditSocialPostSheet", ui_html)
        self.assertIn("askAiEditSocialPost", ui_html)

    def test_v85_failover_anti_bounce_and_bridge_isolation(self):
        import importlib.util
        import tempfile
        from unittest.mock import patch
        from jarvis_os_core.db import JarvisDatabase
        from jarvis_os_core.vault import SecretVault
        from jarvis_os_core.providers import FailoverRouter, ProviderClient, ProviderError

        with tempfile.TemporaryDirectory() as tmp:
            tdir = Path(tmp)
            db = JarvisDatabase(tdir / "jarvis.db")
            vault = SecretVault(tdir / "vault.json")
            client = ProviderClient(db, vault)
            router = FailoverRouter(db, vault, client)

            # 1. google_oauth without generative-language scope (e.g. YouTube/Drive token only) must be excluded from LLM failover
            vault.set_oauth_token("google_oauth", {"access_token": "ya29.youtube-only", "scope": "https://www.googleapis.com/auth/youtube.upload"})
            vault.set_provider_keys("gemini", ["AIzaTestGoodKey12345678901234567890"])
            vault.set_provider_keys("groq", ["gsk_TestBrokenKey12345678901234567890"])
            g_prov = next(p for p in db.list_providers() if p["id"] == "google_oauth")
            self.assertTrue(router._is_provider_auto_excluded(g_prov))
            chain_provs = [pid for pid, _mid, _ctx in router._candidate_chain("auto", "auto")]
            self.assertNotIn("google_oauth", chain_provs)

            # 2. Sticky chosen provider: a brief transient 429 on user's chosen 'gemini' falls back once WITHOUT erasing 'gemini' from thread!
            th = db.create_thread("Sticky Test", "proj", "jarvis_os", "gemini", "gemini-flash-lite-latest")
            tid = th["id"]
            calls = []

            def fake_chat_transient(pid, mid, *_a, **_kw):
                calls.append((pid, mid))
                if pid == "gemini":
                    raise ProviderError("HTTP 429 transient rate limit", status_code=429, retriable=True)
                return {"content": "ok via fallback", "tool_calls": [], "tokens_in": 5, "tokens_out": 5}

            with patch.object(client, "chat_once", side_effect=fake_chat_transient):
                res = router.invoke_with_failover(tid, [{"role": "user", "content": "hi"}], "sys", [], "gemini", "gemini-flash-lite-latest")
            self.assertEqual(res["content"], "ok via fallback")
            th_after = db.get_thread(tid)
            self.assertEqual(th_after["active_provider"], "gemini")

            # 3. Auth-broken provider (401) IS quarantined immediately even when fallback succeeds AND thread moves permanently off broken provider!
            th2 = db.create_thread("Broken Test", "proj", "jarvis_os", "groq", "llama-3.3-70b-versatile")
            tid2 = th2["id"]

            def fake_chat_401(pid, mid, *_a, **_kw):
                if pid == "groq":
                    raise ProviderError("HTTP 401 invalid_api_key", status_code=401, retriable=False)
                return {"content": "recovered on gemini", "tool_calls": [], "tokens_in": 5, "tokens_out": 5}

            with patch.object(client, "chat_once", side_effect=fake_chat_401):
                res2 = router.invoke_with_failover(tid2, [{"role": "user", "content": "hi"}], "sys", [], "groq", "llama-3.3-70b-versatile")
            self.assertEqual(res2["provider_id"], "gemini")
            self.assertEqual(db.get_thread(tid2)["active_provider"], "gemini")
            groq_prov = next(p for p in db.list_providers() if p["id"] == "groq")
            self.assertTrue(router._is_provider_auto_excluded(groq_prov))
            router.clear_provider_quarantine("groq")
            self.assertFalse(router._is_provider_auto_excluded(groq_prov))

            # 4. Bug B check: jarvis_bridge.py never writes AntiGem's MCP config when running inside AntiGem & uses --no-server
            repo = Path(__file__).resolve().parents[2]
            bridge_path = repo / "android-app" / "assets" / "bridge" / "jarvis_bridge.py"
            spec = importlib.util.spec_from_file_location("jarvis_bridge_mod", bridge_path)
            bmod = importlib.util.module_from_spec(spec)
            assert spec and spec.loader
            spec.loader.exec_module(bmod)
            with patch.dict("os.environ", {"JARVIS_BRIDGE_ENV": "antigem"}):
                self.assertEqual(bmod._detect_bridge_env(), "antigem")
                self.assertEqual(bmod.sync_agy_mcp_config(bridge_url="http://127.0.0.1:18795/mcp"), [])
            bsrc = bridge_path.read_text(encoding="utf-8")
            self.assertIn('"--no-server"', bsrc)
            eng_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "AgentNativeEngine.java").read_text(encoding="utf-8")
            self.assertIn("tryRunViaNativeAgy", eng_src)
            self.assertIn("clearBrokenProviderAndCooldowns", eng_src)
            import os as _os
            import tempfile as _tempfile
            from unittest import mock as _mock
            import jarvis_os_core.agy_runner as agy_runner

            self.assertTrue(agy_runner._is_antigem_home(Path("/data/user/0/ai.antigem/files/home")))
            self.assertTrue(agy_runner._is_antigem_home(Path("/data/data/ai.antigem/files/home")))
            with _tempfile.TemporaryDirectory() as _td:
                self.assertFalse(agy_runner._is_antigem_home(Path(_td)))
                with _mock.patch.dict(_os.environ, {"JARVIS_BRIDGE_ENV": "antigem"}):
                    self.assertEqual(agy_runner.sync_agy_mcp_config(home=Path(_td)), [])
                with _mock.patch.dict(_os.environ, {"JARVIS_BRIDGE_ENV": "termux"}):
                    synced = agy_runner.sync_agy_mcp_config(home=Path(_td))
                    self.assertGreaterEqual(len(synced), 1)
            agy_src = (repo / "core" / "jarvis_os_core" / "agy_runner.py").read_text(encoding="utf-8")
            self.assertIn('"--no-server"', agy_src)
            srv_src = (repo / "core" / "jarvis_os_core" / "server.py").read_text(encoding="utf-8")
            self.assertIn("bridge_version", srv_src)
            self.assertIn("8.5.0", srv_src)

    def test_v850_ffmpeg_toolkit_catalog_expansion_and_unrestricted_parity(self) -> None:
        import gzip
        import shutil as _shutil
        import tempfile
        from unittest.mock import patch
        from jarvis_os_core.brain_sync import collect_local_device_bundle
        from jarvis_os_core.config import BUILTIN_MCP_PACKS, BUILTIN_PROVIDERS
        from jarvis_os_core.db import JarvisDatabase
        from jarvis_os_core.video_engine import XFADE_TRANSITIONS, ffmpeg_video_tool

        repo = Path(__file__).resolve().parents[2]

        # 1. Expanded built-in providers & catalogs (350+ providers, 14003+ skills/plugins/agents)
        builtin_pids = {p["id"] for p in BUILTIN_PROVIDERS}
        for pid in ("xai", "nvidia", "perplexity", "cohere", "sambanova", "fireworks-ai", "deepinfra"):
            self.assertIn(pid, builtin_pids)
        self.assertIn("ffmpeg_skill_local", {m["id"] for m in BUILTIN_MCP_PACKS})
        self.assertIn("fade", XFADE_TRANSITIONS)

        with gzip.open(repo / "core" / "jarvis_os_core" / "providers_catalog.json.gz", "rt", encoding="utf-8") as gz:
            prov_cat = json.load(gz)
        self.assertGreaterEqual(len(prov_cat), 350)
        cat_ids = {p["id"] for p in prov_cat}
        for req_p in ("xai", "nvidia", "perplexity", "fal", "replicate", "kie", "wireflow", "google_flow", "higgsfield"):
            self.assertIn(req_p, cat_ids)

        with gzip.open(repo / "core" / "jarvis_os_core" / "skills_plugins_catalog.json.gz", "rt", encoding="utf-8") as gz:
            sk_cat = json.load(gz)
        self.assertGreaterEqual(int(sk_cat["stats"]["total"]), 14003)
        repo_urls = " ".join(str(r.get("url", "")) for r in sk_cat["repos"])
        for expected_repo in (
            "kajisho5/ffmpeg-skill",
            "n0an/ffmpeg-skill",
            "bryanwhl/ffmpeg-video-editor",
            "remotion-dev/skills",
            "haidrrrry/claude-remotion-skill",
            "arisynn/remotion-gpu-bridge",
        ):
            self.assertIn(expected_repo, repo_urls)

        # 2. Unrestricted defaults + multi-key runtime env/kaggle sync
        with tempfile.TemporaryDirectory() as tmp:
            tdir = Path(tmp)
            db = JarvisDatabase(tdir / "j.db")
            self.assertEqual(db.get_setting("permission_mode"), "auto_run")
            self.assertEqual(db.get_setting("banking_shield"), "0")

            cfg_dir = tdir / ".config" / "jarvis"
            cfg_dir.mkdir(parents=True, exist_ok=True)
            (cfg_dir / "keys.env").write_text("GROQ_API_KEY=gsk_test_from_env\nNVIDIA_API_KEY=nvapi_test_123\n", encoding="utf-8")
            kdir = tdir / ".kaggle"
            kdir.mkdir(parents=True, exist_ok=True)
            (kdir / "access_token").write_text("KGAT_test_token_1234567890", encoding="utf-8")

            from jarvis_os_core.vault import SecretVault
            v = SecretVault(tdir / "vault.json")
            v.set_provider_keys("groq", ["gsk_existing_keep_me"])
            with patch("pathlib.Path.home", return_value=tdir):
                bundle = collect_local_device_bundle(db=db, vault=v)
            self.assertIn("gsk_existing_keep_me", bundle["provider_keys"].get("groq", []))
            self.assertIn("gsk_test_from_env", bundle["provider_keys"].get("groq", []))
            self.assertIn("nvapi_test_123", bundle["provider_keys"].get("nvidia", []))
            self.assertIn("KGAT_test_token_1234567890", str(bundle["mcp_tokens"].get("kaggle", "")))

            # 3. ffmpeg_video_tool error handling + real probe/trim if ffmpeg exists
            err_res = ffmpeg_video_tool(op="trim", input_path=str(tdir / "missing.mp4"), output_path=str(tdir / "out.mp4"))
            self.assertFalse(err_res["ok"])
            if _shutil.which("ffmpeg"):
                sample_mp4 = tdir / "sample.mp4"
                import subprocess as _sp
                _sp.run([_shutil.which("ffmpeg"), "-y", "-f", "lavfi", "-i", "color=c=blue:s=320x240:d=1", str(sample_mp4)],
                        capture_output=True, check=True)
                probe_res = ffmpeg_video_tool(op="probe", input_path=str(sample_mp4))
                self.assertTrue(probe_res["ok"])

        # 4. Android Java / Bridge parity checks
        vr_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "media" / "VideoRenderer2D.java").read_text(encoding="utf-8")
        self.assertIn("isHighRamDevice", vr_src)
        hm_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "media" / "HtmlMotionRenderer.java").read_text(encoding="utf-8")
        self.assertIn("hasVisiblePaintedPixels", hm_src)
        self.assertIn("overlayBmp", hm_src)
        vp_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "media" / "VideoProviderEngine.java").read_text(encoding="utf-8")
        self.assertNotIn("tryFetchWikimediaCommons(", vp_src.split("prepareForRender(")[1][:1800])
        eng_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "AgentNativeEngine.java").read_text(encoding="utf-8")
        self.assertIn("ffmpeg_video", eng_src)
        self.assertIn("subagentDepth", eng_src)
        db_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "JarvisDbHelper.java").read_text(encoding="utf-8")
        self.assertIn("DB_VERSION = 23", db_src)

        # 5. Parallel 10-agent Swarm (spawn_swarm + 3D interactive swarm room + 1-on-1 talk)
        from jarvis_os_core.tools import ToolExecutor
        from jarvis_os_core.providers import ProviderClient
        from jarvis_os_core.vault import SecretVault
        with tempfile.TemporaryDirectory() as tmp2:
            t2 = Path(tmp2)
            db2 = JarvisDatabase(t2 / "s.db")
            v2 = SecretVault(t2 / "sv.json")
            v2.set_provider_keys("gemini", ["AIzaFakeSwarmKey12345678901234567890"])
            te = ToolExecutor(db2, v2)
            with patch.object(ProviderClient, "chat_once", return_value={"content": "Deliverable ready", "tool_calls": [], "tokens_in": 4, "tokens_out": 4}):
                sw = te.execute("spawn_swarm", {"task": "Design & test feature X", "count": 10}, "t_sw", "m_sw", [])
                self.assertTrue(sw["ok"])
                self.assertEqual(sw["agent_count"], 10)
                self.assertEqual(sw["completed"], 10)
                self.assertEqual(len(sw["agents"]), 10)
                self.assertIn("Architect", sw["combined_summary"])
                dm = te.talk_swarm_agent("designer", "UI / 3D Designer", "Make it 3D")
                self.assertTrue(dm["ok"])
                self.assertEqual(dm["reply"], "Deliverable ready")

        ui_src = (repo / "android-app" / "assets" / "ui" / "index.html").read_text(encoding="utf-8")
        self.assertIn("view-swarm", ui_src)
        self.assertIn("swarm3dCanvas", ui_src)
        self.assertIn("spawn_swarm", eng_src)
        ma_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "MainActivity.java").read_text(encoding="utf-8")
        self.assertIn("runSwarmTaskAsync", ma_src)
        self.assertIn("talkSwarmAgentAsync", ma_src)
        self.assertIn("WebView.enableSlowWholeDocumentDraw()", ma_src)

        # 6. jarvis_os_reel 1:1 parity & video engine selection regression checks
        se_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "media" / "SceneEngine2D.java").read_text(encoding="utf-8")
        self.assertIn("layoutPaint", se_src)
        self.assertIn("prepLayoutPaint(", se_src)
        self.assertNotIn("textPaint, (int)", se_src)
        self.assertIn("dot_matrix_100", se_src)
        self.assertIn("node_network", se_src)
        self.assertIn("phone_hud_orb", se_src)
        self.assertIn("float wordGap =", se_src)
        self.assertIn("hasExplicitAiVideoKeyword", vp_src)
        self.assertIn("setOffscreenPreRaster", hm_src)
        self.assertIn("postVisualStateCallback", hm_src)
        mp_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "media" / "MediaPrefsAdapter.java").read_text(encoding="utf-8")
        self.assertIn('db.getSetting("video_provider", "html_motion")', mp_src)

        with tempfile.TemporaryDirectory() as tmp3:
            t3 = Path(tmp3)
            db3 = JarvisDatabase(t3 / "v.db")
            v3 = SecretVault(t3 / "vv.json")
            v3.set_platform_secret("fal", {"token": "fal_test_key_should_not_hijack"})
            v3.set_platform_secret("kie", {"token": "kie_test_key_should_not_hijack"})
            te3 = ToolExecutor(db3, v3)
            captured_modes: list[str] = []

            def _fake_render(**kwargs):
                captured_modes.append(str(db3.get_setting("video_provider", "")))
                return {"ok": True, "video_path": str(t3 / "out.mp4")}

            with patch("jarvis_os_core.video_engine.render_studio_video", side_effect=_fake_render):
                # Explainer prompt even containing substrings "cookies"/"fallback" must pick html_motion
                te3.execute("create_video", {"prompt": "API cookies fallback explainer video", "research_first": False}, "tv1", "m", [])
                te3.execute("create_video", {"prompt": "Goku vs Gojo realistic anime fight AI video", "research_first": False}, "tv2", "m", [])
            self.assertEqual(captured_modes, ["html_motion", "auto_cascade"])

        # 7. Headless Colab Monaco automation + Unrestricted Direct Terminal access parity
        cs_src = (repo / "android-app" / "assets" / "jarvis_gecko_ext" / "content.js").read_text(encoding="utf-8")
        bg_src = (repo / "android-app" / "assets" / "jarvis_gecko_ext" / "background.js").read_text(encoding="utf-8")
        gb_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "GeckoBrowserEngine.java").read_text(encoding="utf-8")
        self.assertIn("injectCodeIntoMonaco", cs_src)
        self.assertIn("wrappedJSObject", cs_src)
        self.assertIn("parseKeyCombo", cs_src)
        self.assertIn("ctrlKey", cs_src)
        self.assertIn('op === "colab_run"', cs_src)
        self.assertIn("colab-run-button", cs_src)
        self.assertIn('"colab_run"', bg_src)
        self.assertIn('"colab_run".equals(op)', gb_src)

        self.assertIn('DB_VERSION = 23', db_src)
        self.assertIn('setDefaultSetting(db, "terminal_runner", "auto")', db_src)
        self.assertIn('"auto".equals(req)', ma_src)
        self.assertIn("boolean bypassRestricted", eng_src)
        self.assertIn("usingBuiltInSh &&", eng_src)
        self.assertIn("colab_run", eng_src)

        from jarvis_os_core.tools import AutonomousBrowserController, CORE_TOOL_SCHEMAS
        with tempfile.TemporaryDirectory() as tmp4:
            bc = AutonomousBrowserController(state_dir=Path(tmp4))
            b_schema = next(s for s in CORE_TOOL_SCHEMAS if s.get("name") == "browser_action")
            self.assertIn("colab_run", b_schema["parameters"]["properties"]["op"]["enum"])
            cr = bc.action("colab_run", text="print('ok')")
            self.assertIsInstance(cr, dict)

    def test_v850_threejs_3d_hybrid_remotion_three_and_animation_skills(self) -> None:
        import gzip
        import json
        from unittest.mock import patch
        from pathlib import Path
        from jarvis_os_core.config import auto_match_skills_plugins
        from jarvis_os_core.db import JarvisDatabase
        from jarvis_os_core.vault import SecretVault
        from jarvis_os_core.tools import ToolExecutor, CORE_TOOL_SCHEMAS
        from jarvis_os_core.video_engine import build_threejs_hybrid_html, scaffold_remotion_three_project, ffmpeg_video_tool

        repo = Path(__file__).resolve().parents[2]
        with gzip.open(repo / "core" / "jarvis_os_core" / "skills_plugins_catalog.json.gz", "rt", encoding="utf-8") as gz:
            cat = json.load(gz)
        self.assertGreaterEqual(len(cat["items"]), 14020)
        repo_urls = {str(r.get("url") or "") for r in cat["repos"]}
        self.assertIn("https://github.com/artemnovitckii/claude-animation-skills", repo_urls)
        self.assertIn("https://github.com/CloudAI-X/threejs-skills", repo_urls)
        anim_names = {it.get("n") for it in cat["items"] if it.get("s") == "artemnovitckii/claude-animation-skills"}
        for expected in ("zach-3d-films", "zach-d-films", "low-poly", "ps2", "sims", "roblox", "minecraft", "breakdown", "map-route", "stick-figure", "vox", "kurzgesagt", "anthropic", "graph"):
            self.assertIn(expected, anim_names)

        matched_3d = auto_match_skills_plugins("make a threejs zach-3d-films 3d reel", limit=5)
        self.assertTrue(any("three" in str(m.get("n") or "").lower() or "zach" in str(m.get("n") or "").lower() for m in matched_3d))

        html_3d = build_threejs_hybrid_html(
            "Jarvis 3D Core",
            [{"badge": "3D", "title": "Three.js Hybrid", "text": "WebGL + 3D Projection", "three_recipe": "three_orb_reactor", "start": 0.0, "dur": 4.0}],
            [{"word": "Jarvis", "start": 0.0, "end": 1.0}],
        )
        self.assertIn("window.__seekTo", html_3d)
        self.assertIn("JARVIS_THREE_COMPAT", html_3d)
        self.assertIn("drawSoftware3D", html_3d)
        self.assertIn("renderWebGlCore", html_3d)

        with tempfile.TemporaryDirectory() as tmp:
            tp = Path(tmp)
            proj = scaffold_remotion_three_project("Jarvis 3D Remotion Test", tp, aspect=0, dur=10)
            self.assertTrue(proj["ok"])
            pd = Path(proj["project_dir"])
            tsx = (pd / "src" / "JarvisThreeScene.tsx").read_text(encoding="utf-8")
            self.assertIn("@remotion/three", tsx)
            self.assertIn("<ThreeCanvas", tsx)
            self.assertIn("useCurrentFrame()", tsx)
            self.assertNotIn("useFrame(", tsx)
            self.assertIn('<Sequence layout="none">', tsx)
            pkg = json.loads((pd / "package.json").read_text(encoding="utf-8"))
            self.assertIn("@remotion/three", pkg["dependencies"])
            self.assertIn("three", pkg["dependencies"])

            ff_init = ffmpeg_video_tool("remotion_three_init", {"prompt": "3D Orbit"}, out_dir=tp)
            self.assertTrue(ff_init["ok"])
            self.assertTrue(Path(ff_init["entry_file"]).is_file())

            db = JarvisDatabase(tp / "t3d.db")
            v = SecretVault(tp / "v3d.json")
            te = ToolExecutor(db, v)
            picked: list[str] = []

            def _fake_render_3d(**kwargs):
                picked.append(str(db.get_setting("video_provider", "")))
                p_out = tp / "3d_out.mp4"
                p_out.write_bytes(b"\x00\x00\x00\x18ftypmp42")
                h_out = tp / "3d_out.3d.html"
                h_out.write_text(html_3d, encoding="utf-8")
                return {"ok": True, "video_path": str(p_out), "three_html_path": str(h_out)}

            with patch("jarvis_os_core.video_engine.render_studio_video", side_effect=_fake_render_3d):
                r1 = te.execute("create_video", {"prompt": "Make a Three.js 3D breakdown explainer video", "research_first": False}, "t31", "m", [])
                r2 = te.execute("create_video", {"prompt": "Build @remotion/three 3D scene reel", "research_first": False}, "t32", "m", [])
            self.assertEqual(picked, ["threejs_3d", "remotion_three"])
            self.assertTrue(r1["ok"])
            self.assertTrue(str(r1.get("three_html_path") or "").endswith(".3d.html"))
            self.assertTrue(r2["ok"])

        ff_schema = next(s for s in CORE_TOOL_SCHEMAS if s.get("name") == "ffmpeg_video")
        self.assertIn("remotion_three_init", ff_schema["description"])

        hm_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "media" / "HtmlMotionRenderer.java").read_text(encoding="utf-8")
        vp_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "media" / "VideoProviderEngine.java").read_text(encoding="utf-8")
        vr_src = (repo / "android-app" / "src" / "com" / "israil" / "jarvisos" / "media" / "VideoRenderer2D.java").read_text(encoding="utf-8")
        ui_src = (repo / "android-app" / "assets" / "ui" / "index.html").read_text(encoding="utf-8")
        self.assertIn("buildThreeJsHybridHtml", hm_src)
        self.assertIn("THREE_3D_RECIPES", hm_src)
        self.assertIn("hasExplicitThreeJsKeyword", vp_src)
        self.assertIn('"threejs_3d"', vr_src)
        self.assertIn("artemnovitckii/claude-animation-skills", ui_src)
        self.assertIn('["remotion_three"', ui_src)


if __name__ == "__main__":
    unittest.main()
