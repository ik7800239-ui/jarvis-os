"""Professional IDE-grade coding tools shared by JarvisOS Core and Bridge."""

from __future__ import annotations

import fnmatch
import json
import re
import shlex
from pathlib import Path
from typing import Any, Callable


SKIP_DIRS = {".git", "node_modules", "__pycache__", "build", ".gradle", "dist", ".venv", ".mypy_cache", ".pytest_cache"}

SYMBOL_PATTERNS = [
    ("py_def", re.compile(r"^\s*(async\s+def|def|class)\s+([A-Za-z_][A-Za-z0-9_]*)\b([^\n:]*)")),
    ("js_ts", re.compile(r"^\s*(?:export\s+)?(?:default\s+)?(?:async\s+)?(function\*?|class|interface|type|enum)\s+([A-Za-z_$][A-Za-z0-9_$]*)\b([^\n{;]*)")),
    ("js_arrow", re.compile(r"^\s*(?:export\s+)?(?:const|let)\s+([A-Za-z_$][A-Za-z0-9_$]*)\s*=\s*(?:async\s*)?(?:\([^)]*\)|[A-Za-z_$][A-Za-z0-9_$]*)\s*=>")),
    ("java_kt", re.compile(r"^\s*(?:(?:public|private|protected|static|final|abstract|synchronized|override|suspend)\s+)+(?:class|interface|enum|object|fun|[A-Za-z0-9_<>\[\],.?]+)\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?:\([^)]*\))?")),
    ("go_rs", re.compile(r"^\s*(?:pub\s+)?(?:async\s+)?(fn|func|struct|trait|impl)\s+(?:\([^)]*\)\s*)?([A-Za-z_][A-Za-z0-9_]*)")),
]

CODE_EXTS = {".py", ".java", ".kt", ".js", ".ts", ".tsx", ".jsx", ".go", ".rs", ".c", ".cpp", ".h", ".hpp", ".html", ".sh"}


def exec_multi_edit(
    path_obj: Path,
    edits: list[dict[str, Any]],
    before_write: Callable[[], None] | None = None,
) -> dict[str, Any]:
    if not path_obj.is_file():
        return {"ok": False, "error": f"File not found: {path_obj}"}
    if not isinstance(edits, list) or not edits:
        return {"ok": False, "error": "edits must be a non-empty list of {target, replacement}"}
    raw = path_obj.read_text(encoding="utf-8", errors="replace")
    updated = raw
    for idx, ed in enumerate(edits):
        if not isinstance(ed, dict):
            return {"ok": False, "error": f"Edit #{idx} must be an object"}
        target = str(ed.get("target", ""))
        repl = str(ed.get("replacement", ""))
        if not target:
            return {"ok": False, "error": f"Edit #{idx} has empty target"}
        if target not in updated:
            return {"ok": False, "error": f"Edit #{idx} target text not found in {path_obj}"}
        updated = updated.replace(target, repl, 1)
    if before_write is not None:
        before_write()
    path_obj.write_text(updated, encoding="utf-8")
    return {
        "ok": True,
        "edited": str(path_obj),
        "edits_applied": len(edits),
        "bytes": len(updated.encode("utf-8")),
    }


def exec_find_files(
    root_obj: Path,
    pattern: str = "",
    ext: str = "",
    max_results: int = 80,
) -> dict[str, Any]:
    if not root_obj.exists():
        return {"ok": False, "error": f"Path not found: {root_obj}"}
    if root_obj.is_file():
        st = root_obj.stat()
        return {"ok": True, "root": str(root_obj), "count": 1, "files": [{"path": str(root_obj), "size": st.st_size, "mtime": round(st.st_mtime, 1)}]}

    exts = {("." + e.strip().lstrip(".").lower()) for e in (ext or "").split(",") if e.strip()}
    pat = (pattern or "").strip().lower()
    cap = max(1, min(300, int(max_results or 80)))
    hits: list[tuple[float, dict[str, Any]]] = []

    for p in root_obj.rglob("*"):
        if any(part in SKIP_DIRS for part in p.parts):
            continue
        if not p.is_file():
            continue
        if exts and p.suffix.lower() not in exts:
            continue
        rel = str(p.relative_to(root_obj))
        if pat:
            low_rel = rel.lower()
            low_name = p.name.lower()
            if "*" in pat or "?" in pat:
                if not (fnmatch.fnmatch(low_name, pat) or fnmatch.fnmatch(low_rel, pat)):
                    continue
            elif pat not in low_rel:
                continue
        try:
            st = p.stat()
            hits.append((st.st_mtime, {"path": str(p), "rel": rel, "size": st.st_size, "mtime": round(st.st_mtime, 1)}))
        except Exception:
            continue

    hits.sort(key=lambda item: item[0], reverse=True)
    out = [item[1] for item in hits[:cap]]
    return {"ok": True, "root": str(root_obj), "count": len(out), "total_matched": len(hits), "files": out}


def exec_code_symbols(
    target_obj: Path,
    query: str = "",
    max_results: int = 120,
) -> dict[str, Any]:
    if not target_obj.exists():
        return {"ok": False, "error": f"Path not found: {target_obj}"}
    files: list[Path]
    if target_obj.is_file():
        files = [target_obj]
    else:
        files = [
            p for p in sorted(target_obj.rglob("*"))
            if p.is_file() and p.suffix.lower() in CODE_EXTS and not any(part in SKIP_DIRS for part in p.parts)
        ][:200]

    q = (query or "").strip().lower()
    cap = max(1, min(300, int(max_results or 120)))
    symbols: list[str] = []
    for f in files:
        try:
            lines = f.read_text(encoding="utf-8", errors="ignore").splitlines()
        except Exception:
            continue
        label = f.name if not target_obj.is_file() else str(f.name)
        for idx, line in enumerate(lines, 1):
            stripped = line.strip()
            if not stripped or stripped.startswith(("//", "#", "/*", "*")):
                continue
            for kind, rx in SYMBOL_PATTERNS:
                m = rx.match(line)
                if not m:
                    continue
                if kind == "java_kt" and any(kw in stripped.split("(")[0].split() for kw in ("return", "if", "for", "while", "catch", "switch", "new")):
                    break
                sig = re.sub(r"\s+", " ", stripped)[:110]
                if q and q not in sig.lower() and q not in str(f).lower():
                    break
                symbols.append(f"{f}:{idx} | {sig}")
                if len(symbols) >= cap:
                    return {"ok": True, "target": str(target_obj), "count": len(symbols), "symbols": symbols}
                break
    return {"ok": True, "target": str(target_obj), "count": len(symbols), "symbols": symbols}


def exec_git_tool(
    run_fn: Callable[[str, str, int], dict[str, Any]],
    repo_path: Path,
    op: str = "status",
    message: str = "",
    extra_args: str = "",
) -> dict[str, Any]:
    op_c = (op or "status").strip().lower()
    rp = str(repo_path if repo_path.is_dir() else repo_path.parent)
    qrp = shlex.quote(rp)
    if op_c == "status":
        cmd = f"git -C {qrp} status -sb"
    elif op_c == "diff":
        cmd = f"git -C {qrp} diff --stat && git -C {qrp} diff {extra_args}".strip()
    elif op_c == "log":
        cmd = f"git -C {qrp} log --oneline -n 20 {extra_args}".strip()
    elif op_c == "branch":
        cmd = f"git -C {qrp} branch -vv {extra_args}".strip()
    elif op_c == "checkout":
        cmd = f"git -C {qrp} checkout {extra_args}".strip()
    elif op_c == "stash":
        cmd = f"git -C {qrp} stash {extra_args}".strip()
    elif op_c == "pull":
        cmd = f"git -C {qrp} pull --ff-only"
    elif op_c == "commit":
        msg = (message or "Update via JarvisOS").strip()
        cmd = f"git -C {qrp} add -A && git -C {qrp} commit -m {shlex.quote(msg)}"
    else:
        return {"ok": False, "error": f"Unsupported git_tool op: {op}"}
    res = run_fn(cmd, rp, 60)
    return {"op": op_c, **res}


def exec_project_check(
    run_fn: Callable[[str, str, int], dict[str, Any]],
    project_path: Path,
    explicit_cmd: str = "",
) -> dict[str, Any]:
    proj = project_path if project_path.is_dir() else project_path.parent
    stack = "custom"
    cmd = (explicit_cmd or "").strip()
    if not cmd:
        if (proj / "core" / "tests").is_dir() or (proj / "tests").is_dir():
            if (proj / "core" / "jarvis_os_core").is_dir():
                stack = "python_jarvis_core"
                cmd = "PYTHONPATH=core python3 -m unittest discover -s core/tests -v"
            else:
                stack = "python_unittest"
                cmd = "python3 -m unittest discover -v"
        elif (proj / "package.json").is_file():
            try:
                pkg = json.loads((proj / "package.json").read_text(encoding="utf-8", errors="ignore"))
                scripts = pkg.get("scripts") or {}
            except Exception:
                scripts = {}
            pm = "npm" if (proj / "package-lock.json").is_file() else "pnpm"
            stack = f"node_{pm}"
            if "typecheck" in scripts:
                cmd = f"{pm} run typecheck"
            elif "test" in scripts:
                cmd = f"{pm} test"
            elif "lint" in scripts:
                cmd = f"{pm} run lint"
            elif "build" in scripts:
                cmd = f"{pm} run build"
            else:
                cmd = "node --version"
        elif (proj / "Cargo.toml").is_file():
            stack = "rust_cargo"
            cmd = "cargo check --message-format=short"
        elif (proj / "go.mod").is_file():
            stack = "golang"
            cmd = "go test ./..."
        elif (proj / "android-app" / "build.py").is_file():
            stack = "android_apk"
            cmd = "python3 android-app/build.py"
        else:
            stack = "python_compileall"
            cmd = "python3 -m compileall -q ."
    res = run_fn(cmd, str(proj), 120)
    return {"detected_stack": stack, **res}
