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
            res_dis = self.agent.tools.execute("mcp_call", {"server_id": "mcp_custom_auth", "tool_name": "ping"}, "t0", "m0", [])
            self.assertFalse(res_dis["ok"])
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


if __name__ == "__main__":
    unittest.main()
