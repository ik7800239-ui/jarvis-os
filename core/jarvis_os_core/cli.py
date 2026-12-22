"""CLI entrypoint for `jarvis-os` (works across Linux .deb and Termux/Android)."""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from . import __version__
from .agent import JarvisAgent
from .brain_sync import export_backup_archive, sync_brain
from .db import JarvisDatabase
from .server import serve_forever
from .vault import SecretVault


def _build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="jarvis-os", description="JarvisOS (israil-ai) — AI IDE, Terminal & Multi-Provider Agent")
    p.add_argument("--version", action="version", version=f"jarvis-os {__version__}")
    sub = p.add_subparsers(dest="cmd")

    sub.add_parser("gui", help="Launch PyQt5 Desktop App (Linux .deb)")

    s_srv = sub.add_parser("serve", help="Run JarvisOS local bridge server (127.0.0.1:18765)")
    s_srv.add_argument("--host", default="127.0.0.1")
    s_srv.add_argument("--port", type=int, default=18765)

    s_ask = sub.add_parser("ask", help="Run a one-shot agent turn with tools & auto-switch")
    s_ask.add_argument("prompt", nargs="+")
    s_ask.add_argument("--thread", default="")
    s_ask.add_argument("--provider", default="")
    s_ask.add_argument("--model", default="")

    s_chat = sub.add_parser("chat", help="Interactive terminal chat session (with /switch provider command)")
    s_chat.add_argument("--thread", default="")

    s_prov = sub.add_parser("providers", help="List configured providers and masked keys")
    s_prov.add_argument("--test", default="", help="Test a provider ID")
    s_prov.add_argument("--load-models", default="", help="Fetch live models for provider ID")

    s_sync = sub.add_parser("sync-brain", help="Import local memories, skills, and workspace projects into JarvisOS")
    s_sync.add_argument("--import-tokens", action="store_true", help="Also import local workspace API tokens cleanly into encrypted Vault")

    s_bkp = sub.add_parser("backup", help="Export JarvisOS backup JSON")
    s_bkp.add_argument("--dest", default=str(Path.home() / ".jarvis-os" / "backups"))

    sub.add_parser("doctor", help="Inspect Python, PyQt5, DB, and tool readiness")
    return p


def main(argv: list[str] | None = None) -> int:
    parser = _build_parser()
    args = parser.parse_args(argv)
    cmd = args.cmd or "doctor"

    if cmd == "gui":
        try:
            from jarvis_os_gui.app import launch_gui
        except ImportError:
            sys.stderr.write("PyQt5 GUI package not found on PYTHONPATH. Run `jarvis-os chat` or `jarvis-os serve` in terminal mode.\n")
            return 1
        return launch_gui()

    if cmd == "serve":
        serve_forever(host=args.host, port=args.port)
        return 0

    db = JarvisDatabase()
    vault = SecretVault()
    agent = JarvisAgent(db=db, vault=vault)

    if cmd == "doctor":
        has_pyqt5 = False
        try:
            import PyQt5  # noqa: F401
            has_pyqt5 = True
        except Exception:
            pass
        provs = db.list_providers()
        print(json.dumps({
            "version": __version__,
            "python": sys.version.split()[0],
            "pyqt5_installed": has_pyqt5,
            "db_path": str(db.db_path),
            "threads": len(db.list_threads()),
            "providers": len(provs),
            "models": sum(len(p.get("models") or []) for p in provs),
            "memories": len(db.list_memories()),
        }, indent=2))
        return 0

    if cmd == "sync-brain":
        rep = sync_brain(db, vault, import_local_tokens=args.import_tokens)
        print(json.dumps(rep, indent=2))
        return 0

    if cmd == "backup":
        path = export_backup_archive(db, vault, args.dest)
        print(f"Backup written to: {path}")
        return 0

    if cmd == "providers":
        if args.test:
            print(json.dumps(agent.client.test_connection(args.test), indent=2))
            return 0
        if args.load_models:
            print(json.dumps(agent.client.fetch_models(args.load_models), indent=2))
            return 0
        for p in db.list_providers():
            keys = vault.get_provider_keys(p["id"])
            has_oauth = bool(vault.get_oauth_token(p["id"]))
            print(f"- {p['id']:14s} | {p['name']:32s} | keys={len(keys)} oauth={has_oauth} status={p['last_status']}")
        return 0

    if cmd == "ask":
        tid = args.thread or db.create_thread()["id"]
        out = agent.run_turn(
            thread_id=tid,
            user_text=" ".join(args.prompt),
            provider_override=args.provider or None,
            model_override=args.model or None,
        )
        print(f"[{out['provider_id']}/{out['model_id']} • {out['thought_ms']}ms • thread={tid}]\n{out['content']}")
        return 0

    if cmd == "chat":
        tid = args.thread or db.create_thread(title="Terminal Chat")["id"]
        print(f"JarvisOS Terminal Chat (thread={tid}). Commands: /switch <provider> <model>, /history, /exit")
        while True:
            try:
                line = input("\nyou> ").strip()
            except (EOFError, KeyboardInterrupt):
                print()
                break
            if not line:
                continue
            if line in ("/exit", "/quit"):
                break
            if line.startswith("/switch "):
                parts = line.split()
                if len(parts) >= 3:
                    db.switch_thread_model(tid, parts[1], parts[2])
                    print(f"Switched thread {tid} -> {parts[1]}/{parts[2]} (Zero-Amnesia intact!)")
                continue
            if line == "/history":
                for m in db.get_messages(tid):
                    print(f"  {m['role']} ({m['provider_id']}/{m['model_id']}): {m['content'][:100]}")
                continue
            try:
                res = agent.run_turn(tid, line)
                print(f"\njarvis [{res['provider_id']}/{res['model_id']} • {res['thought_ms']}ms]> {res['content']}")
            except Exception as exc:
                print(f"\n[error] {exc}")
        return 0

    parser.print_help()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
