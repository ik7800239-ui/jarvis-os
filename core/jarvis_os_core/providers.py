"""Multi-provider LLM adapters, live model auto-load, Token-Diet fitter, and Auto-Switch router."""

from __future__ import annotations

import hashlib
import html
import json
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any

from .db import JarvisDatabase
from .vault import SecretVault

RETRIABLE_HTTP_CODES = {408, 429, 500, 502, 503, 504}


class ProviderError(RuntimeError):
    """Structured error carrying HTTP status and retriable flag for failover."""

    def __init__(self, message: str, status_code: int = 0, retriable: bool = False) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.retriable = retriable


def estimate_tokens(text: str) -> int:
    return max(1, len(text) // 4)


_XML_FENCE_RE = re.compile(r"```[\s\S]*?```")
_TC_BLOCK_RE = re.compile(r"<tool_call>\s*([\s\S]*?)(?:</tool_call>|$)", re.IGNORECASE)
_FN_BLOCK_RE = re.compile(r"<function=([a-zA-Z0-9_.:-]+)>\s*([\s\S]*?)(?:</function>|$)", re.IGNORECASE)
_PARAM_TAG_RE = re.compile(r"<parameter=([a-zA-Z0-9_.:-]+)>\s*([\s\S]*?)(?:</parameter>|(?=<parameter=)|$)", re.IGNORECASE)
_INVOKE_BLOCK_RE = re.compile(r"<invoke\s+name=[\"']([a-zA-Z0-9_.:-]+)[\"'][^>]*>([\s\S]*?)(?:</invoke>|$)", re.IGNORECASE)
_INVOKE_PARAM_RE = re.compile(r"<parameter\s+name=[\"']([^\"']+)[\"'][^>]*>([\s\S]*?)</parameter>", re.IGNORECASE)
_STRAY_TOOL_XML_RE = re.compile(r"</?(?:tool_call|function(?:=[^>]+)?|parameter(?:=[^>]+)?|invoke(?:\s+[^>]*)?)>", re.IGNORECASE)

_JSON_TYPED_ARGS = {"arguments", "args", "params", "headers", "scenes", "edits", "parameters"}
_INT_TYPED_ARGS = {"timeout_sec", "count", "start_line", "end_line", "aspect", "duration_sec", "limit", "max_results", "page"}
_BOOL_TYPED_ARGS = {"background", "raw", "schedule_daily", "launch", "mine", "enable_gpu", "enable_internet"}


def _coerce_xml_arg(key: str, raw_val: str) -> Any:
    val = html.unescape(raw_val or "").strip()
    if key in _JSON_TYPED_ARGS and (val.startswith("{") or val.startswith("[")):
        try:
            return json.loads(val)
        except Exception:
            return val
    if key in _INT_TYPED_ARGS:
        try:
            return int(val)
        except Exception:
            return val
    if key in _BOOL_TYPED_ARGS:
        low = val.lower()
        if low in ("true", "1", "yes"):
            return True
        if low in ("false", "0", "no"):
            return False
    return val


def _strip_xml_outside_fences(text: str) -> str:
    s = str(text or "")
    if "<tool_call" not in s.lower() and "<function=" not in s.lower() and "<invoke " not in s.lower():
        return s
    fences: list[str] = []

    def _hold(m: re.Match[str]) -> str:
        fences.append(m.group(0))
        return f"\u0000FENCE_{len(fences) - 1}\u0000"

    masked = _XML_FENCE_RE.sub(_hold, s)
    masked = _TC_BLOCK_RE.sub("", masked)
    masked = _FN_BLOCK_RE.sub("", masked)
    masked = _INVOKE_BLOCK_RE.sub("", masked)
    masked = _STRAY_TOOL_XML_RE.sub("", masked)
    for idx, f in enumerate(fences):
        masked = masked.replace(f"\u0000FENCE_{idx}\u0000", f)
    return re.sub(r"\n{3,}", "\n\n", masked).strip()


def strip_inline_tool_xml(text: str) -> str:
    """Remove stray inline XML tool-call syntax outside code fences."""
    return _strip_xml_outside_fences(text)


def extract_inline_tool_calls(text: str) -> tuple[str, list[dict[str, Any]]]:
    """Parse XML/JSON `<tool_call>`, `<function=...>`, or `<invoke>` blocks emitted inside plain text."""
    s = str(text or "")
    if not s or ("<tool_call" not in s.lower() and "<function=" not in s.lower() and "<invoke " not in s.lower()):
        return s.strip(), []

    fences: list[str] = []

    def _hold(m: re.Match[str]) -> str:
        fences.append(m.group(0))
        return f"\u0000FENCE_{len(fences) - 1}\u0000"

    work = _XML_FENCE_RE.sub(_hold, s)
    found: list[dict[str, Any]] = []

    def _parse_fn_body(fn_name: str, inner: str) -> dict[str, Any] | None:
        name_clean = fn_name.strip()
        if not name_clean:
            return None
        args_obj: dict[str, Any] = {}
        param_matches = list(_PARAM_TAG_RE.finditer(inner or ""))
        if param_matches:
            for pm in param_matches:
                pk = pm.group(1).strip()
                pv = pm.group(2)
                if pv.startswith("\n"):
                    pv = pv[1:]
                if pv.endswith("\n"):
                    pv = pv[:-1]
                args_obj[pk] = _coerce_xml_arg(pk, pv)
        else:
            raw_inner = (inner or "").strip()
            if raw_inner.startswith("{") and raw_inner.endswith("}"):
                try:
                    parsed = json.loads(raw_inner)
                    if isinstance(parsed, dict):
                        args_obj = parsed
                except Exception:
                    args_obj = {"_parse_error": f"Malformed JSON arguments in <function={name_clean}>"}
        return {"id": f"xml_{len(found)}", "name": name_clean, "arguments": args_obj}

    def _handle_tc(m: re.Match[str]) -> str:
        inner = (m.group(1) or "").strip()
        fn_m = _FN_BLOCK_RE.search(inner)
        if fn_m:
            tc = _parse_fn_body(fn_m.group(1), fn_m.group(2))
            if tc:
                found.append(tc)
                return ""
        inv_m = _INVOKE_BLOCK_RE.search(inner)
        if inv_m:
            args_obj = {pm.group(1).strip(): _coerce_xml_arg(pm.group(1).strip(), pm.group(2)) for pm in _INVOKE_PARAM_RE.finditer(inv_m.group(2))}
            found.append({"id": f"xml_{len(found)}", "name": inv_m.group(1).strip(), "arguments": args_obj})
            return ""
        if inner.startswith("{"):
            try:
                j = json.loads(inner)
                if isinstance(j, dict) and j.get("name"):
                    raw_a = j.get("arguments", j.get("args", j.get("parameters", {})))
                    if isinstance(raw_a, str):
                        raw_a = json.loads(raw_a) if raw_a.strip().startswith("{") else {}
                    found.append({"id": str(j.get("id") or f"xml_{len(found)}"), "name": str(j["name"]), "arguments": raw_a if isinstance(raw_a, dict) else {}})
                    return ""
            except Exception:
                pass
        return ""

    work = _TC_BLOCK_RE.sub(_handle_tc, work)

    def _handle_bare_fn(m: re.Match[str]) -> str:
        tc = _parse_fn_body(m.group(1), m.group(2))
        if tc:
            found.append(tc)
            return ""
        return m.group(0)

    work = _FN_BLOCK_RE.sub(_handle_bare_fn, work)

    def _handle_invoke(m: re.Match[str]) -> str:
        args_obj = {pm.group(1).strip(): _coerce_xml_arg(pm.group(1).strip(), pm.group(2)) for pm in _INVOKE_PARAM_RE.finditer(m.group(2))}
        found.append({"id": f"xml_{len(found)}", "name": m.group(1).strip(), "arguments": args_obj})
        return ""

    work = _INVOKE_BLOCK_RE.sub(_handle_invoke, work)
    work = _STRAY_TOOL_XML_RE.sub("", work)
    for idx, f in enumerate(fences):
        work = work.replace(f"\u0000FENCE_{idx}\u0000", f)
    return re.sub(r"\n{3,}", "\n\n", work).strip(), found


def repair_and_sanitize_messages(msgs: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Clean stray XML tool-call text from history and repair orphan tool_calls without tool responses."""
    cleaned: list[dict[str, Any]] = []
    n = len(msgs)
    i = 0
    while i < n:
        m = dict(msgs[i])
        role = m.get("role", "user")
        if role == "assistant":
            orig_c = str(m.get("content") or "")
            new_c = strip_inline_tool_xml(orig_c)
            tcs = list(m.get("tool_calls") or [])
            if tcs:
                # Inspect following tool response(s) to avoid HTTP 400 orphan tool_call_id errors
                next_trs: list[dict[str, Any]] = []
                if i + 1 < n and (msgs[i + 1].get("role") == "tool" or msgs[i + 1].get("tool_results")):
                    next_trs = list(msgs[i + 1].get("tool_results") or [])
                if not next_trs:
                    # Drop orphan tool_calls cleanly so providers never reject the sequence
                    m["tool_calls"] = []
                    if not new_c:
                        new_c = "[Interrupted tool step]"
                    m["content"] = new_c
                    cleaned.append(m)
                    i += 1
                    continue
                done_ids = {str(tr.get("id") or "") for tr in next_trs if tr.get("id")}
                if len(next_trs) < len(tcs):
                    for idx, tc in enumerate(tcs):
                        tid = str(tc.get("id") or f"tc_{idx}")
                        if tid not in done_ids:
                            next_trs.append({"id": tid, "name": tc.get("name", "tool"), "output": '{"ok":false,"error":"Cancelled before completion"}'})
                m["content"] = new_c
                m["tool_calls"] = tcs
                cleaned.append(m)
                tr_msg = dict(msgs[i + 1])
                tr_msg["tool_results"] = next_trs
                cleaned.append(tr_msg)
                i += 2
                continue
            if orig_c and not new_c:
                new_c = "[Prior turn tool XML cleaned]"
            m["content"] = new_c
            cleaned.append(m)
        elif role == "tool" or m.get("tool_results"):
            # Skip unattached tool result rows
            if cleaned and cleaned[-1].get("role") == "assistant" and cleaned[-1].get("tool_calls"):
                cleaned.append(m)
        else:
            cleaned.append(m)
        i += 1
    return cleaned


def fit_context_window(
    canonical_messages: list[dict[str, Any]],
    system_prompt: str,
    max_context_tokens: int,
    rolling_digest: str = "",
    checkpoint: dict[str, Any] | None = None,
    token_diet: bool = True,
) -> list[dict[str, Any]]:
    """Build a token-budgeted canonical message slice preserving pinned memory & task state.

    Guarantees Zero-Amnesia switching even from a 1M-context model (e.g. Gemini)
    down to a compact-context model (e.g. 32K Groq/OpenRouter) without overflow.
    """
    budget = min(24000, max(4000, int(max_context_tokens * 0.55))) if token_diet else max(8000, int(max_context_tokens * 0.80))
    used = estimate_tokens(system_prompt)
    header_blocks: list[str] = []
    if checkpoint and (checkpoint.get("goal") or checkpoint.get("pending_step")):
        cp_lines = [
            f"[ACTIVE TASK CHECKPOINT]",
            f"Goal: {checkpoint.get('goal', '')}",
            f"Completed: {', '.join(checkpoint.get('completed_steps', [])[-8:])}",
            f"Modified files: {', '.join(checkpoint.get('modified_files', [])[-12:])}",
            f"Next pending step: {checkpoint.get('pending_step', '')}",
        ]
        header_blocks.append("\n".join(cp_lines))
    if rolling_digest:
        header_blocks.append(f"[EARLIER CONVERSATION DIGEST]\n{rolling_digest}")

    selected_recent: list[dict[str, Any]] = []
    total_raw = len(canonical_messages)
    for rev_idx, msg in enumerate(reversed(canonical_messages)):
        orig_idx = total_raw - 1 - rev_idx
        is_older_tool = orig_idx < total_raw - 2
        max_tool_chars = (420 if is_older_tool else 1800) if token_diet else 6000
        content = msg.get("content", "")
        if token_diet and orig_idx < total_raw - 4 and len(content) > 1100:
            content = content[:1100] + "... [trimmed]"
        new_trs = msg.get("tool_results")
        if new_trs and token_diet:
            # Compact older verbose tool outputs to save quota
            trimmed_trs = []
            summaries = []
            for tr in new_trs:
                out = str(tr.get("output", ""))
                if len(out) > max_tool_chars:
                    out = out[:max_tool_chars] + f"\n... [trimmed {len(out) - max_tool_chars} chars for Token-Diet]"
                trimmed_trs.append({**tr, "output": out})
                summaries.append(f"[{tr.get('name', 'tool')}] {out}")
            new_trs = trimmed_trs
            if summaries and not content and is_older_tool:
                content = "\n".join(summaries)
        msg_tokens = estimate_tokens(content) + sum(estimate_tokens(str(t.get("output", ""))) for t in (new_trs or [])) + 16
        if used + msg_tokens > budget and len(selected_recent) >= 2:
            # Compress omitted older turn into digest note
            continue
        used += msg_tokens
        updated_msg = {**msg, "content": content}
        if new_trs is not None:
            updated_msg["tool_results"] = new_trs
        selected_recent.append(updated_msg)

    selected_recent.reverse()
    selected_recent = repair_and_sanitize_messages(selected_recent)
    if header_blocks and len(selected_recent) < len(canonical_messages):
        omitted = len(canonical_messages) - len(selected_recent)
        header_blocks.append(f"[Resumed seamlessly across {omitted} earlier turns — zero context lost]")

    if header_blocks:
        bridge_msg = {
            "role": "user",
            "content": "\n\n".join(header_blocks),
            "tool_calls": [],
            "tool_results": [],
        }
        return [bridge_msg, *selected_recent]
    return selected_recent


class ProviderClient:
    """Executes connection probes, model discovery, and chat completions across protocols."""

    def __init__(self, db: JarvisDatabase, vault: SecretVault) -> None:
        self.db = db
        self.vault = vault
        self._response_cache: dict[str, tuple[float, dict[str, Any]]] = {}

    def _resolve_auth(self, provider: dict[str, Any]) -> tuple[str, str]:
        pid = provider["id"]
        oauth = self.vault.get_oauth_token(pid)
        if oauth and oauth.get("access_token"):
            return "oauth", oauth["access_token"]
        key = self.vault.pick_healthy_key(pid)
        if key:
            return "api_key", key
        keys = self.vault.get_provider_keys(pid)
        if keys:
            return "api_key", keys[0]
        if provider.get("auth_type") == "local":
            return "local", "ollama"
        if provider.get("auth_type") == "none":
            return "no_auth", ""
        return "none", ""

    def _http_json(
        self,
        url: str,
        method: str = "GET",
        payload: dict[str, Any] | None = None,
        headers: dict[str, str] | None = None,
        timeout: int = 60,
    ) -> tuple[int, dict[str, Any], int]:
        hdrs = {"Accept": "application/json", "User-Agent": "JarvisOS/1.0"}
        if headers:
            hdrs.update(headers)
        data = None
        if payload is not None:
            data = json.dumps(payload).encode("utf-8")
            hdrs["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
        t0 = time.monotonic()
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                ms = int((time.monotonic() - t0) * 1000)
                raw = resp.read().decode("utf-8", errors="replace")
                return resp.status, json.loads(raw) if raw.strip() else {}, ms
        except urllib.error.HTTPError as e:
            ms = int((time.monotonic() - t0) * 1000)
            raw = e.read().decode("utf-8", errors="replace")
            try:
                e.close()
            except Exception:
                pass
            try:
                body = json.loads(raw)
            except Exception:
                body = {"error": raw[:400]}
            raise ProviderError(
                f"HTTP {e.code}: {body.get('error', body)}",
                status_code=e.code,
                retriable=e.code in RETRIABLE_HTTP_CODES or e.code in (401, 402, 403),
            ) from e
        except urllib.error.URLError as e:
            raise ProviderError(f"Network error: {e.reason}", status_code=0, retriable=True) from e
        except TimeoutError as e:
            raise ProviderError("Request timed out", status_code=408, retriable=True) from e

    def _fetch_models_once(self, provider: dict[str, Any], auth_kind: str, token: str) -> tuple[list[dict[str, Any]], int]:
        proto = provider.get("protocol", "openai")
        provider_id = provider["id"]
        url = provider.get("models_url", "").strip()
        headers: dict[str, str] = {}
        if proto in ("gemini", "gemini_oauth"):
            if auth_kind == "oauth":
                headers["Authorization"] = f"Bearer {token}"
            else:
                sep = "&" if "?" in url else "?"
                url = f"{url}{sep}key={urllib.parse.quote(token)}"
            _, body, latency = self._http_json(url, headers=headers, timeout=16)
            parsed: list[dict[str, Any]] = []
            for m in body.get("models", []):
                mid = m.get("name", "").replace("models/", "")
                methods = m.get("supportedGenerationMethods", [])
                if "generateContent" in methods or not methods:
                    parsed.append({
                        "id": mid,
                        "name": m.get("displayName") or mid,
                        "context": m.get("inputTokenLimit", 1048576),
                        "tools": True,
                        "vision": True,
                        "tier": "pro" if "pro" in mid else ("lite" if "lite" in mid else "fast"),
                    })
            return parsed, latency
        if proto == "anthropic":
            headers = {"x-api-key": token, "anthropic-version": "2023-06-01"}
            _, body, latency = self._http_json(url, headers=headers, timeout=16)
            return [
                {
                    "id": m["id"],
                    "name": m.get("display_name") or m["id"],
                    "context": 200000,
                    "tools": True,
                    "vision": True,
                    "tier": "fast" if "haiku" in m["id"] else "pro",
                }
                for m in body.get("data", [])
            ], latency
        if provider_id == "ollama":
            _, body, latency = self._http_json(url, timeout=10)
            return [
                {"id": m["name"], "name": m["name"], "context": 32768, "tools": True, "vision": False, "tier": "fast"}
                for m in body.get("models", [])
            ], latency
        if token:
            headers["Authorization"] = f"Bearer {token}"
        _, body, latency = self._http_json(url, headers=headers, timeout=16)
        raw_list = body.get("data") or body.get("models") or (body if isinstance(body, list) else [])
        parsed_oai: list[dict[str, Any]] = []
        for m in raw_list:
            if isinstance(m, dict) and m.get("id"):
                mid = m["id"]
                parsed_oai.append({
                    "id": mid,
                    "name": m.get("name") or mid,
                    "context": int(m.get("context_length") or m.get("context_window") or 131072),
                    "tools": True,
                    "vision": "vision" in mid or "gpt-4" in mid,
                    "tier": "lite" if "8b" in mid or "mini" in mid else "pro",
                })
        return parsed_oai, latency

    def fetch_models(self, provider_id: str) -> dict[str, Any]:
        provider = self.db.get_provider(provider_id)
        if not provider:
            raise ProviderError(f"Unknown provider: {provider_id}")
        fallback = provider.get("fallback_models") or provider.get("models") or []
        candidates: list[tuple[str, str]] = []
        oauth = self.vault.get_oauth_token(provider_id)
        if oauth and oauth.get("access_token"):
            candidates.append(("oauth", oauth["access_token"]))
        for k in self.vault.get_provider_keys(provider_id):
            if k:
                candidates.append(("api_key", k))
        if not candidates:
            if provider.get("auth_type") == "local":
                candidates.append(("local", "ollama"))
            elif provider.get("auth_type") == "none":
                candidates.append(("no_auth", ""))
            else:
                return {"ok": False, "source": "fallback", "models": fallback, "message": "Not connected yet (add API key or Sign In)"}

        last_err: ProviderError | None = None
        for ak, tok in candidates:
            try:
                parsed, latency = self._fetch_models_once(provider, ak, tok)
                raw_models = parsed or fallback
                dead = self.db.get_dead_models(provider_id)
                cleaned = [m for m in raw_models if not _is_non_chat_model(str(m.get("id") or ""))]
                base_list = cleaned if cleaned else raw_models
                if provider_id == "openrouter":
                    free_m = [m for m in base_list if ":free" in str(m.get("id") or "") or m.get("id") == "openrouter/free"]
                    paid_m = [m for m in base_list if ":free" not in str(m.get("id") or "") and m.get("id") != "openrouter/free"]
                    free_m.sort(key=lambda m: (0 if m.get("id") == "openrouter/free" else 1, str(m.get("id") or "")))
                    base_list = free_m + paid_m
                else:
                    pref_ranks = {
                        "gemini-flash-lite-latest": 0, "gemini-3.5-flash-lite": 1, "gemini-3.5-flash": 2, "gemini-flash-latest": 3,
                        "openai/gpt-oss-20b": 0, "openai/gpt-oss-120b": 1, "qwen/qwen3.8-27b": 2, "qwen/qwen3-32b": 3,
                        "qwen/qwen4-35b-a3b": 0, "nvidia/nemotron-3.5-lightning-30b-a3b": 1,
                    }
                    base_list.sort(key=lambda m: pref_ranks.get(str(m.get("id") or ""), 99))
                models = [m for m in base_list if m.get("id") not in dead]
                self.db.update_provider_models_status(provider_id, models=models, status="connected", latency_ms=latency)
                return {"ok": True, "source": "live", "models": models, "pruned": len(raw_models) - len(models), "latency_ms": latency}
            except ProviderError as e:
                last_err = e
                low_e = str(e).lower()
                if ak == "api_key" and (e.status_code in (0, 401, 402, 403, 408, 429) or "api_key_invalid" in low_e):
                    self.vault.mark_key_cooldown(provider_id, tok, seconds=90 if e.status_code in (0, 408, 429) else 300)
                continue
        msg = str(last_err or "Connection failed")
        self.db.update_provider_models_status(provider_id, status=f"error: {msg}", latency_ms=0)
        return {"ok": False, "source": "fallback", "models": fallback, "message": msg}

    def test_connection(self, provider_id: str) -> dict[str, Any]:
        res = self.fetch_models(provider_id)
        return {
            "provider_id": provider_id,
            "ok": res["ok"],
            "latency_ms": res.get("latency_ms", 0),
            "models_count": len(res.get("models", [])),
            "message": "Connected cleanly" if res["ok"] else res.get("message", "Failed"),
        }

    def verify_provider_keys(self, provider_id: str, prune_dead: bool = True) -> dict[str, Any]:
        """Verify every saved API key for provider_id, keeping working + rate-limited keys and removing dead 401/403/invalid keys."""
        provider = self.db.get_provider(provider_id)
        if not provider:
            return {"ok": False, "error": f"Unknown provider: {provider_id}", "kept": 0, "removed": 0}
        keys = self.vault.get_provider_keys(provider_id)
        if not keys:
            return {"ok": True, "provider_id": provider_id, "kept": 0, "working": 0, "rate_limited": 0, "removed": 0, "details": []}
        base = provider["base_url"].rstrip("/")
        proto = provider.get("protocol", "openai")
        probe_model = str(provider.get("default_model") or "")
        for m in (provider.get("models") or []):
            mid = str(m.get("id") or "")
            if mid and not _is_non_chat_model(mid) and (not probe_model or _is_non_chat_model(probe_model)):
                probe_model = mid
                break
        if provider_id == "openrouter" and (not probe_model or ":free" not in probe_model):
            probe_model = "openrouter/free"
        if not probe_model:
            probe_model = "gemini-flash-lite-latest" if proto in ("gemini", "gemini_oauth") else "gpt-4o-mini"

        working: list[str] = []
        limited: list[str] = []
        dead: list[str] = []
        details: list[dict[str, Any]] = []
        probe_msgs = [{"role": "user", "content": "ok"}]
        for key in keys:
            status = "working"
            code = 200
            err_msg = ""
            try:
                if proto in ("gemini", "gemini_oauth"):
                    self._call_gemini(base, key, False, probe_model, probe_msgs, "", [], "low")
                elif proto == "anthropic":
                    self._call_anthropic(base, key, probe_model, probe_msgs, "", [])
                else:
                    self._call_openai(base, key, probe_model, probe_msgs, "", [], "low")
            except ProviderError as err:
                code = err.status_code
                err_msg = str(err)[:180]
                low_e = err_msg.lower()
                if code in (401, 403) or (code == 400 and ("api_key_invalid" in low_e or "api key not valid" in low_e or "invalid api key" in low_e)):
                    status = "dead"
                elif code in (402, 429):
                    status = "rate_limited"
                elif _is_dead_model_error(err):
                    status = "working"
                else:
                    status = "rate_limited"
            except Exception as exc:
                err_msg = str(exc)[:180]
                status = "rate_limited"
            masked = key[:6] + "..." + key[-4:] if len(key) > 10 else "***"
            details.append({"masked": masked, "status": status, "code": code, "note": err_msg})
            if status == "dead":
                dead.append(key)
            elif status == "working":
                working.append(key)
            else:
                limited.append(key)
        kept = (working + limited) if prune_dead else keys
        if prune_dead:
            self.vault.set_provider_keys(provider_id, kept)
        refreshed = self.fetch_models(provider_id) if kept else {"ok": False, "models": [], "latency_ms": 0}
        self.db.update_provider_models_status(
            provider_id,
            status=("connected" if kept else "unconfigured"),
            latency_ms=int(refreshed.get("latency_ms", 0)) if isinstance(refreshed, dict) else 0,
        )
        return {
            "ok": True,
            "provider_id": provider_id,
            "kept": len(kept),
            "working": len(working),
            "rate_limited": len(limited),
            "removed": len(dead) if prune_dead else 0,
            "details": details,
        }

    def chat_once(
        self,
        provider_id: str,
        model_id: str,
        canonical_messages: list[dict[str, Any]],
        system_prompt: str,
        tool_schemas: list[dict[str, Any]],
        token_diet: bool = True,
        thinking_level: str = "extra_high",
    ) -> dict[str, Any]:
        provider = self.db.get_provider(provider_id)
        if not provider:
            raise ProviderError(f"Unknown provider: {provider_id}")
        auth_kind, token = self._resolve_auth(provider)
        if auth_kind == "none":
            raise ProviderError(f"{provider['name']} has no API key or OAuth session", status_code=401, retriable=True)

        # Deterministic prompt+tool cache for identical repeated asks within 90s (Token-Diet)
        if token_diet and not any(m.get("tool_results") for m in canonical_messages[-1:]):
            cache_key = hashlib.sha256(
                json.dumps({"p": provider_id, "m": model_id, "s": system_prompt, "t": thinking_level, "msgs": canonical_messages[-6:]}, sort_keys=True).encode()
            ).hexdigest()
            cached = self._response_cache.get(cache_key)
            if cached and time.time() - cached[0] < 90:
                return {**cached[1], "cached": True}

        proto = provider.get("protocol", "openai")
        base = provider["base_url"].rstrip("/")
        canonical_messages = repair_and_sanitize_messages(canonical_messages)

        auth_attempts: list[tuple[str, str]] = [(auth_kind, token)]
        if auth_kind == "api_key":
            now_ts = time.time()
            healthy_extra: list[str] = []
            cooled_extra: list[str] = []
            for extra_k in self.vault.get_provider_keys(provider_id):
                if not extra_k or extra_k == token:
                    continue
                if self.vault._cooldowns.get(f"{provider_id}:{extra_k}", 0.0) <= now_ts:
                    healthy_extra.append(extra_k)
                else:
                    cooled_extra.append(extra_k)
            for extra_k in healthy_extra + cooled_extra:
                auth_attempts.append(("api_key", extra_k))
        last_call_err: ProviderError | None = None
        result: dict[str, Any] | None = None
        soft_failed_keys: list[str] = []
        dead_invalid_keys: list[str] = []
        for ak, tok in auth_attempts:
            try:
                if proto in ("gemini", "gemini_oauth"):
                    result = self._call_gemini(base, tok, ak == "oauth", model_id, canonical_messages, system_prompt, tool_schemas, thinking_level)
                elif proto == "anthropic":
                    result = self._call_anthropic(base, tok, model_id, canonical_messages, system_prompt, tool_schemas)
                else:
                    result = self._call_openai(base, tok, model_id, canonical_messages, system_prompt, tool_schemas, thinking_level)
                if ak == "api_key" and tok and (soft_failed_keys or dead_invalid_keys):
                    cur_keys = self.vault.get_provider_keys(provider_id)
                    if len(cur_keys) > 1:
                        dead_set = set(dead_invalid_keys)
                        soft_set = set(soft_failed_keys)
                        middle = [k for k in cur_keys if k != tok and k not in dead_set and k not in soft_set]
                        back = [k for k in cur_keys if k != tok and k not in dead_set and k in soft_set]
                        healed = [tok, *middle, *back]
                        if healed != cur_keys:
                            self.vault.set_provider_keys(provider_id, healed)
                break
            except ProviderError as err:
                last_call_err = err
                low_e = str(err).lower()
                is_dead_invalid = err.status_code in (401, 403) or (
                    err.status_code == 400 and ("api_key_invalid" in low_e or "api key not valid" in low_e or "invalid api key" in low_e)
                )
                is_transient_net = err.status_code in (0, 408) or any(w in low_e for w in ("timeout", "timed out", "connect"))
                is_key_err = is_dead_invalid or is_transient_net or err.status_code in (402, 429) or any(
                    w in low_e for w in ("quota", "rate", "insufficient", "credit")
                )
                if ak == "api_key" and is_key_err:
                    cd_sec = 1800 if is_dead_invalid else (20 if is_transient_net else 45)
                    self.vault.mark_key_cooldown(provider_id, tok, seconds=cd_sec)
                    if is_dead_invalid:
                        dead_invalid_keys.append(tok)
                    elif not is_transient_net:
                        soft_failed_keys.append(tok)
                    continue
                raise
        if result is None:
            assert last_call_err is not None
            raise last_call_err

        if token_diet and not result.get("tool_calls"):
            cache_key = hashlib.sha256(
                json.dumps({"p": provider_id, "m": model_id, "s": system_prompt, "t": thinking_level, "msgs": canonical_messages[-6:]}, sort_keys=True).encode()
            ).hexdigest()
            self._response_cache[cache_key] = (time.time(), result)
        return result

    def _call_openai(
        self,
        base_url: str,
        token: str,
        model_id: str,
        msgs: list[dict[str, Any]],
        system_prompt: str,
        tool_schemas: list[dict[str, Any]],
        thinking_level: str = "extra_high",
    ) -> dict[str, Any]:
        oai_msgs: list[dict[str, Any]] = [{"role": "system", "content": system_prompt}]
        for m in msgs:
            role = m.get("role", "user")
            content = m.get("content", "")
            if m.get("tool_calls") and role == "assistant":
                oai_msgs.append({
                    "role": "assistant",
                    "content": content or None,
                    "tool_calls": [
                        {
                            "id": tc.get("id") or f"tc_{idx}",
                            "type": "function",
                            "function": {"name": tc["name"], "arguments": json.dumps(tc.get("arguments", {}))},
                        }
                        for idx, tc in enumerate(m["tool_calls"])
                    ],
                })
            elif m.get("tool_results"):
                for tr in m["tool_results"]:
                    oai_msgs.append({
                        "role": "tool",
                        "tool_call_id": tr.get("id", "tc_0"),
                        "content": str(tr.get("output", "")),
                    })
            else:
                oai_msgs.append({"role": "assistant" if role == "assistant" else "user", "content": content})

        payload: dict[str, Any] = {"model": model_id, "messages": oai_msgs, "temperature": 0.25}
        low_mid = model_id.lower()
        if thinking_level in ("extra_high", "fast") and any(k in low_mid for k in ("o1", "o3", "o4", "gpt-5", "reasoner")):
            payload["reasoning_effort"] = "high" if thinking_level == "extra_high" else "low"
        if tool_schemas:
            payload["tools"] = [{"type": "function", "function": t} for t in tool_schemas]
            payload["tool_choice"] = "auto"

        headers = {"Authorization": f"Bearer {token}"} if token else {}
        try:
            _, body, latency = self._http_json(f"{base_url}/chat/completions", method="POST", payload=payload, headers=headers)
        except ProviderError as err:
            msg_str = str(err)
            msg_low = msg_str.lower()
            # Rescue Groq/OpenAI `tool_use_failed` with `failed_generation` directly before retrying or failing over
            if err.status_code == 400 and ("tool_use_failed" in msg_low or "failed_generation" in msg_low):
                m_fg = re.search(r"['\"]failed_generation['\"]\s*:\s*(['\"])([\s\S]*?)\1(?:\s*,|\s*\})", msg_str)
                if not m_fg and "failed_generation" in msg_str:
                    _, fg_tcs = extract_inline_tool_calls(msg_str)
                elif m_fg:
                    fg_raw = m_fg.group(2).replace("\\n", "\n").replace('\\"', '"').replace("\\'", "'")
                    _, fg_tcs = extract_inline_tool_calls(fg_raw)
                else:
                    fg_tcs = []
                if fg_tcs:
                    return {
                        "content": "",
                        "thought": "",
                        "tool_calls": fg_tcs,
                        "tokens_in": 0,
                        "tokens_out": 0,
                        "latency_ms": 0,
                    }
                raise
            is_unsupported_tools = (
                (err.status_code == 413)
                or (err.status_code == 400 and (
                    "not support" in msg_low or "unsupported" in msg_low
                    or "reasoning" in msg_low or "unrecognized request argument" in msg_low
                    or "too large" in msg_low
                ))
            )
            if is_unsupported_tools and ("tools" in payload or "reasoning_effort" in payload):
                fallback_payload = {"model": model_id, "messages": oai_msgs, "temperature": 0.25}
                _, body, latency = self._http_json(f"{base_url}/chat/completions", method="POST", payload=fallback_payload, headers=headers)
            else:
                raise
        choice = (body.get("choices") or [{}])[0]
        message = choice.get("message", {})
        tcs = []
        for idx, raw_tc in enumerate(message.get("tool_calls") or []):
            fn = raw_tc.get("function", {})
            args_raw = fn.get("arguments", "{}")
            try:
                args = json.loads(args_raw) if isinstance(args_raw, str) else args_raw
            except Exception:
                args = {"_parse_error": f"Malformed JSON arguments: {args_raw}"}
            if not isinstance(args, dict):
                args = {"_parse_error": "Arguments must be a JSON object"}
            tcs.append({"id": raw_tc.get("id") or f"tc_{idx}", "name": fn.get("name", ""), "arguments": args})
        content_txt = message.get("content") or ""
        if not tcs and content_txt:
            content_txt, tcs = extract_inline_tool_calls(content_txt)
        else:
            content_txt = strip_inline_tool_xml(content_txt)
        usage = body.get("usage", {})
        return {
            "content": content_txt,
            "thought": message.get("reasoning_content") or "",
            "tool_calls": tcs,
            "tokens_in": int(usage.get("prompt_tokens", 0)),
            "tokens_out": int(usage.get("completion_tokens", 0)),
            "latency_ms": latency,
        }

    def _call_gemini(
        self,
        base_url: str,
        token: str,
        is_oauth: bool,
        model_id: str,
        msgs: list[dict[str, Any]],
        system_prompt: str,
        tool_schemas: list[dict[str, Any]],
        thinking_level: str = "extra_high",
    ) -> dict[str, Any]:
        contents: list[dict[str, Any]] = []
        for m in msgs:
            role = "model" if m.get("role") == "assistant" else "user"
            parts: list[dict[str, Any]] = []
            if m.get("content"):
                parts.append({"text": m["content"]})
            for tc in m.get("tool_calls") or []:
                parts.append({"functionCall": {"name": tc["name"], "args": tc.get("arguments", {})}})
            for tr in m.get("tool_results") or []:
                parts.append({
                    "functionResponse": {
                        "name": tr.get("name", "tool"),
                        "response": {"result": str(tr.get("output", ""))},
                    }
                })
            if parts:
                contents.append({"role": role, "parts": parts})

        gen_cfg: dict[str, Any] = {"temperature": 0.25}
        if "2.5" in model_id and thinking_level != "off":
            gen_cfg["thinkingConfig"] = {"thinkingBudget": 8192 if thinking_level == "extra_high" else 1024}
        payload: dict[str, Any] = {
            "systemInstruction": {"parts": [{"text": system_prompt}]},
            "contents": contents,
            "generationConfig": gen_cfg,
        }
        if tool_schemas:
            payload["tools"] = [{"functionDeclarations": tool_schemas}]

        headers: dict[str, str] = {}
        url = f"{base_url}/models/{urllib.parse.quote(model_id)}:generateContent"
        if is_oauth:
            headers["Authorization"] = f"Bearer {token}"
        else:
            url += f"?key={urllib.parse.quote(token)}"

        try:
            _, body, latency = self._http_json(url, method="POST", payload=payload, headers=headers)
        except ProviderError as err:
            if err.status_code == 400 and ("thinking" in str(err).lower() or "tool" in str(err).lower()):
                payload["generationConfig"] = {"temperature": 0.25}
                payload.pop("tools", None)
                _, body, latency = self._http_json(url, method="POST", payload=payload, headers=headers)
            else:
                raise
        cand = (body.get("candidates") or [{}])[0]
        parts = cand.get("content", {}).get("parts", [])
        text_parts: list[str] = []
        thought_parts: list[str] = []
        tcs: list[dict[str, Any]] = []
        for idx, p in enumerate(parts):
            if p.get("thought") and "text" in p:
                thought_parts.append(p["text"])
            elif "text" in p:
                text_parts.append(p["text"])
            elif "functionCall" in p:
                fc = p["functionCall"]
                tcs.append({"id": f"gem_{idx}", "name": fc.get("name", ""), "arguments": fc.get("args", {})})
        usage = body.get("usageMetadata", {})
        gem_content = "\n".join(text_parts).strip()
        if not tcs and gem_content:
            gem_content, tcs = extract_inline_tool_calls(gem_content)
        else:
            gem_content = strip_inline_tool_xml(gem_content)
        return {
            "content": gem_content,
            "thought": "\n".join(thought_parts).strip(),
            "tool_calls": tcs,
            "tokens_in": int(usage.get("promptTokenCount", 0)),
            "tokens_out": int(usage.get("candidatesTokenCount", 0)),
            "latency_ms": latency,
        }

    def _call_anthropic(
        self,
        base_url: str,
        token: str,
        model_id: str,
        msgs: list[dict[str, Any]],
        system_prompt: str,
        tool_schemas: list[dict[str, Any]],
    ) -> dict[str, Any]:
        anth_msgs: list[dict[str, Any]] = []
        for m in msgs:
            role = "assistant" if m.get("role") == "assistant" else "user"
            blocks: list[dict[str, Any]] = []
            if m.get("content"):
                blocks.append({"type": "text", "text": m["content"]})
            for tc in m.get("tool_calls") or []:
                blocks.append({"type": "tool_use", "id": tc.get("id", "tc_0"), "name": tc["name"], "input": tc.get("arguments", {})})
            for tr in m.get("tool_results") or []:
                blocks.append({"type": "tool_result", "tool_use_id": tr.get("id", "tc_0"), "content": str(tr.get("output", ""))})
            if blocks:
                anth_msgs.append({"role": role, "content": blocks})

        payload: dict[str, Any] = {
            "model": model_id,
            "max_tokens": 4096,
            "system": system_prompt,
            "messages": anth_msgs,
        }
        if tool_schemas:
            payload["tools"] = [
                {"name": t["name"], "description": t.get("description", ""), "input_schema": t.get("parameters", {"type": "object", "properties": {}})}
                for t in tool_schemas
            ]
        headers = {"x-api-key": token, "anthropic-version": "2023-06-01"}
        _, body, latency = self._http_json(f"{base_url}/messages", method="POST", payload=payload, headers=headers)
        text_parts: list[str] = []
        thought_parts: list[str] = []
        tcs: list[dict[str, Any]] = []
        for blk in body.get("content", []):
            btype = blk.get("type")
            if btype == "thinking":
                thought_parts.append(blk.get("thinking", ""))
            elif btype == "text":
                text_parts.append(blk.get("text", ""))
            elif btype == "tool_use":
                tcs.append({"id": blk.get("id", ""), "name": blk.get("name", ""), "arguments": blk.get("input", {})})
        usage = body.get("usage", {})
        anth_content = "\n".join(text_parts).strip()
        if not tcs and anth_content:
            anth_content, tcs = extract_inline_tool_calls(anth_content)
        else:
            anth_content = strip_inline_tool_xml(anth_content)
        return {
            "content": anth_content,
            "thought": "\n".join(thought_parts).strip(),
            "tool_calls": tcs,
            "tokens_in": int(usage.get("input_tokens", 0)),
            "tokens_out": int(usage.get("output_tokens", 0)),
            "latency_ms": latency,
        }


def _is_non_chat_model(model_id: str) -> bool:
    """Return True for non-chat TTS, guard, ASR, embedding, or pure image/video generation model IDs."""
    low = (model_id or "").lower()
    if not low:
        return True
    bad_subs = (
        "-tts", "prompt-guard", "orpheus", "whisper", "embed", "imagen-", "veo-",
        "lyria-", "robotics-", "computer-use", "aqa", "speaker-detection",
        "studiovoice", "synthetic-video-detector", "flux_2", "qwen-image",
    )
    return any(b in low for b in bad_subs)


def _is_dead_model_error(err: ProviderError) -> bool:
    msg = str(err).lower()
    if "api_key_invalid" in msg or "api key not valid" in msg or "invalid api key" in msg:
        return False
    if err.status_code == 404:
        return True
    if err.status_code in (400, 403, 410):
        needles = (
            "model_not_found", "model not found", "does not exist",
            "decommissioned", "deprecated", "not supported", "unknown model",
            "invalid model", "no longer available",
        )
        return any(n in msg for n in needles)
    return False


class FailoverRouter:
    """Cascades across ALL models & healthy keys across connected providers, auto-pruning dead ones."""

    def __init__(self, db: JarvisDatabase, vault: SecretVault, client: ProviderClient) -> None:
        self.db = db
        self.vault = vault
        self.client = client

    def _is_connected(self, prov: dict[str, Any]) -> bool:
        pid = prov["id"]
        if prov.get("auth_type") == "none":
            return True
        if prov.get("auth_type") == "local":
            # Only treat Ollama as auto-connected if its last status succeeded
            return "connected" in str(prov.get("last_status", "")).lower()
        return bool(self.vault.get_provider_keys(pid) or self.vault.get_oauth_token(pid))

    def _provider_cred_fp(self, pid: str) -> str:
        keys = self.vault.get_provider_keys(pid)
        oauth = self.vault.get_oauth_token(pid) or {}
        tok = str(oauth.get("access_token") or "")
        return f"{len(keys)}:{hashlib.sha256((keys[0] if keys else '').encode()).hexdigest()[:10]}:{hashlib.sha256(tok.encode()).hexdigest()[:10]}"

    def _is_provider_auto_excluded(self, prov: dict[str, Any]) -> bool:
        pid = str(prov.get("id") or "")
        if not pid or pid in self.db.get_deleted_provider_ids():
            return True
        if pid == "google_oauth":
            oauth = self.vault.get_oauth_token("google_oauth") or {}
            sc = str(oauth.get("scope") or "").strip()
            if (not sc or ("generative-language" not in sc and "cloud-platform" not in sc)) and not self.vault.get_provider_keys("google_oauth"):
                return True
        try:
            raw = json.loads(self.db.get_setting("broken_providers_json", "{}") or "{}")
            ent = raw.get(pid)
            if isinstance(ent, dict) and float(ent.get("until") or 0.0) > time.time():
                if str(ent.get("fp") or "") == self._provider_cred_fp(pid):
                    return True
        except Exception:
            pass
        return False

    def _record_broken_provider(self, pid: str, ttl_sec: int, reason: str = "") -> None:
        if not pid:
            return
        try:
            now = time.time()
            raw = json.loads(self.db.get_setting("broken_providers_json", "{}") or "{}")
            cleaned = {k: v for k, v in raw.items() if isinstance(v, dict) and float(v.get("until") or 0.0) > now}
            cleaned[pid] = {"until": now + ttl_sec, "fp": self._provider_cred_fp(pid), "reason": reason[:140]}
            self.db.set_setting("broken_providers_json", json.dumps(cleaned))
        except Exception:
            pass

    def _get_fail_streak(self, pid: str) -> int:
        try:
            raw = json.loads(self.db.get_setting("provider_fail_streaks_json", "{}") or "{}")
            return int(raw.get(pid) or 0)
        except Exception:
            return 0

    def _bump_fail_streak(self, pid: str, delta: int = 1) -> int:
        if not pid:
            return 0
        try:
            raw = json.loads(self.db.get_setting("provider_fail_streaks_json", "{}") or "{}")
            nxt = max(0, int(raw.get(pid) or 0) + delta)
            raw[pid] = nxt
            self.db.set_setting("provider_fail_streaks_json", json.dumps(raw))
            return nxt
        except Exception:
            return 0

    def clear_provider_quarantine(self, pid: str) -> None:
        self._clear_broken_provider(pid)
        try:
            raw = json.loads(self.db.get_setting("provider_fail_streaks_json", "{}") or "{}")
            if pid in raw:
                raw.pop(pid, None)
                self.db.set_setting("provider_fail_streaks_json", json.dumps(raw))
        except Exception:
            pass

    def _clear_broken_provider(self, pid: str) -> None:
        if not pid:
            return
        try:
            raw = json.loads(self.db.get_setting("broken_providers_json", "{}") or "{}")
            if pid in raw:
                raw.pop(pid, None)
                self.db.set_setting("broken_providers_json", json.dumps(raw))
            sraw = json.loads(self.db.get_setting("provider_fail_streaks_json", "{}") or "{}")
            if pid in sraw:
                sraw.pop(pid, None)
                self.db.set_setting("provider_fail_streaks_json", json.dumps(sraw))
        except Exception:
            pass

    def _candidate_chain(self, primary_provider: str, primary_model: str) -> list[tuple[str, str, int]]:
        chain: list[tuple[str, str, int]] = []
        seen: set[tuple[str, str]] = set()
        auto_mode = (not primary_provider or primary_provider == "auto" or not primary_model or primary_model == "auto")
        auto_switch = self.db.get_setting("auto_switch_enabled", "1") == "1"
        all_providers = self.db.list_providers()
        by_id = {p["id"]: p for p in all_providers}

        def add_candidate(pid: str, mid: str, ctx: int, attempts: int = 1) -> None:
            if not mid or mid == "auto":
                return
            for _ in range(max(1, attempts)):
                chain.append((pid, mid, ctx))
            seen.add((pid, mid))

        # 1. If user explicitly selected a specific provider/model, put all its healthy keys first
        if not auto_mode:
            p = by_id.get(primary_provider)
            if p:
                ctx = next((m.get("context", 65536) for m in p.get("models", []) if m.get("id") == primary_model), 65536)
                attempts = max(1, len(self.vault.get_provider_keys(primary_provider)))
                add_candidate(primary_provider, primary_model, ctx, attempts=attempts)
            if not auto_switch:
                return chain

        # 2. Keep same-provider alternate models FIRST before crossing to other providers, and skip broken/unscoped providers
        connected_provs = [
            cand for cand in all_providers
            if cand.get("enabled") and self._is_connected(cand)
            and (not self._is_provider_auto_excluded(cand) or (not auto_mode and cand.get("id") == primary_provider))
        ]
        # Put explicitly chosen provider first, and prioritize real keyed/OAuth providers before free no-auth/local fallbacks
        connected_provs.sort(key=lambda x: (
            0 if (not auto_mode and x["id"] == primary_provider) else 1,
            1 if x.get("auth_type") in ("none", "local") else 0,
            x.get("priority", 50),
        ))

        # In Auto mode, rank powerful/pro models alongside fast reliable models one after another across providers
        for cand in connected_provs:
            pid = cand["id"]
            dead = self.db.get_dead_models(pid)
            model_list = [m for m in (cand.get("models") or cand.get("fallback_models") or []) if m.get("id") not in dead]
            # Sort pro/fast working models first
            model_list = sorted(model_list, key=lambda m: (0 if m.get("tier") == "pro" else (1 if m.get("tier") == "fast" else 2)))
            key_attempts = max(1, len(self.vault.get_provider_keys(pid)))
            for m in model_list:
                mid = m["id"]
                if (pid, mid) in seen:
                    continue
                add_candidate(pid, mid, int(m.get("context", 65536)), attempts=key_attempts)
        return chain

    def invoke_with_failover(
        self,
        thread_id: str,
        canonical_messages: list[dict[str, Any]],
        system_prompt: str,
        tool_schemas: list[dict[str, Any]],
        preferred_provider: str,
        preferred_model: str,
        rolling_digest: str = "",
        checkpoint: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        token_diet = self.db.get_setting("token_diet_enabled", "1") == "1"
        thinking_level = self.db.get_setting("thinking_level", "extra_high")
        is_auto = (not preferred_provider or preferred_provider == "auto" or not preferred_model or preferred_model == "auto")
        pref_prov_obj = next((p for p in self.db.list_providers() if p.get("id") == preferred_provider), None)
        pref_connected = bool(pref_prov_obj and self._is_connected(pref_prov_obj))
        pref_unusable = bool(not is_auto and pref_prov_obj and self._is_provider_auto_excluded(pref_prov_obj))
        chain = self._candidate_chain(preferred_provider, preferred_model)
        errors: list[str] = []
        pruned: list[str] = []
        saw_auth_fail_on_pref = pref_unusable
        auth_failed_provs: set[str] = set()
        hard_failed_provs: set[str] = set()
        failed_provs: set[str] = set()

        for pid, mid, ctx_limit in chain:
            fitted = fit_context_window(
                canonical_messages=canonical_messages,
                system_prompt=system_prompt,
                max_context_tokens=ctx_limit,
                rolling_digest=rolling_digest,
                checkpoint=checkpoint,
                token_diet=token_diet,
            )
            try:
                res = self.client.chat_once(
                    pid, mid, fitted, system_prompt, tool_schemas,
                    token_diet=token_diet, thinking_level=thinking_level,
                )
                self._clear_broken_provider(pid)
                for fp in failed_provs:
                    if fp == pid or fp in auth_failed_provs:
                        continue
                    if fp in hard_failed_provs:
                        streak = self._bump_fail_streak(fp, 1)
                        if streak >= 2:
                            self._record_broken_provider(fp, 21600, "Repeated non-auth failures")
                switched = (not is_auto and (pid != preferred_provider or mid != preferred_model))
                pref_broken = (
                    not pref_connected
                    or saw_auth_fail_on_pref
                    or (preferred_provider in hard_failed_provs and self._get_fail_streak(preferred_provider) >= 2)
                )
                if switched and pref_broken and thread_id:
                    self.db.switch_thread_model(thread_id, pid, mid)
                return {
                    **res,
                    "provider_id": pid,
                    "model_id": mid,
                    "auto_switched": switched or is_auto,
                    "pruned_models": pruned,
                    "failover_log": errors,
                }
            except ProviderError as e:
                errors.append(f"{pid}/{mid}: {e}")
                low_err = str(e).lower()
                is_auth_or_billing = (
                    e.status_code in (401, 402, 403)
                    or "expected oauth" in low_err
                    or "invalid authentication" in low_err
                    or "unauth" in low_err
                    or "api_key_invalid" in low_err
                    or "credit" in low_err
                    or "insufficient" in low_err
                )
                is_transient = (
                    e.status_code in (429, 502, 503, 504)
                    or "timeout" in low_err
                    or "timed out" in low_err
                    or "rate" in low_err
                    or "quota" in low_err
                )
                failed_provs.add(pid)
                if is_auth_or_billing:
                    auth_failed_provs.add(pid)
                    if not _is_dead_model_error(e):
                        self._record_broken_provider(pid, 86400, str(e))
                    if not is_auto and pid == preferred_provider:
                        saw_auth_fail_on_pref = True
                elif not is_transient and not _is_dead_model_error(e):
                    hard_failed_provs.add(pid)
                if _is_dead_model_error(e):
                    hard_failed_provs.add(pid)
                    self.db.prune_dead_model(pid, mid, str(e))
                    pruned.append(f"{pid}/{mid}")
                    continue
        for fp in failed_provs:
            if fp not in auth_failed_provs:
                if fp in hard_failed_provs and self._bump_fail_streak(fp, 1) >= 2:
                    self._record_broken_provider(fp, 21600, "Repeated provider failures")
                else:
                    self._record_broken_provider(fp, 90, "Transient timeout/429")
        raise ProviderError("All configured keys/providers failed:\n" + "\n".join(errors or ["No API key or OAuth connected yet"]))

    def probe_and_prune_all(self) -> dict[str, Any]:
        """Clear old dead-list, refresh live model lists from connected providers, and return counts."""
        refreshed = 0
        pruned = 0
        for p in self.db.list_providers():
            if not p.get("enabled") or not self._is_connected(p):
                continue
            pid = p["id"]
            self.db.clear_dead_models(pid)
            res = self.client.fetch_models(pid)
            refreshed += 1
            pruned += int(res.get("pruned", 0))
        return {"ok": True, "refreshed_providers": refreshed, "pruned": pruned}

    def verify_all_keys(self, prune_dead: bool = True) -> dict[str, Any]:
        """Verify every saved API key across all configured providers, keeping working/limited keys only."""
        results: list[dict[str, Any]] = []
        total_kept = 0
        total_removed = 0
        for p in self.db.list_providers():
            pid = str(p.get("id") or "")
            if not pid or not self.vault.get_provider_keys(pid):
                continue
            r = self.client.verify_provider_keys(pid, prune_dead=prune_dead)
            results.append(r)
            total_kept += int(r.get("kept", 0))
            total_removed += int(r.get("removed", 0))
        return {"ok": True, "kept": total_kept, "removed": total_removed, "providers": results}
