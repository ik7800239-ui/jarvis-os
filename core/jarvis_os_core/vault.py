"""Encrypted/Protected Local Secrets & Multi-Key Rotation Vault.

Stores provider API keys, OAuth tokens, and connected platform credentials
(GitHub, Vercel, Monetag, Unity Ads / LevelPlay, AppLovin, itch.io, Google)
strictly in local user storage with zero hardcoded developer secrets.
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import time
from pathlib import Path
from typing import Any

from .config import VAULT_PATH


def _derive_machine_pad() -> bytes:
    seed = f"{os.getuid()}:{Path.home()}:jarvis-os-local-vault-v1".encode("utf-8")
    return hashlib.sha256(seed).digest()


def _xor_obfuscate(raw: bytes, pad: bytes) -> str:
    out = bytes(b ^ pad[i % len(pad)] for i, b in enumerate(raw))
    return base64.urlsafe_b64encode(out).decode("ascii")


def _xor_deobfuscate(token: str, pad: bytes) -> bytes:
    raw = base64.urlsafe_b64decode(token.encode("ascii"))
    return bytes(b ^ pad[i % len(pad)] for i, b in enumerate(raw))


class SecretVault:
    """Manages provider key pools (with rate-limit cooldowns) and platform tokens."""

    def __init__(self, vault_path: Path | str | None = None) -> None:
        self.vault_path = Path(vault_path) if vault_path else VAULT_PATH
        self.vault_path.parent.mkdir(parents=True, exist_ok=True)
        self._pad = _derive_machine_pad()
        self._cooldowns: dict[str, float] = {}

    def _load_data(self) -> dict[str, Any]:
        if not self.vault_path.exists():
            return {"providers": {}, "oauth": {}, "platforms": {}}
        try:
            wrapper = json.loads(self.vault_path.read_text(encoding="utf-8"))
            if "enc" in wrapper:
                raw = _xor_deobfuscate(wrapper["enc"], self._pad)
                return json.loads(raw.decode("utf-8"))
            return wrapper
        except Exception:
            return {"providers": {}, "oauth": {}, "platforms": {}}

    def _save_data(self, data: dict[str, Any]) -> None:
        raw = json.dumps(data, ensure_ascii=False).encode("utf-8")
        payload = {"v": 1, "enc": _xor_obfuscate(raw, self._pad)}
        self.vault_path.write_text(json.dumps(payload, indent=2), encoding="utf-8")
        try:
            os.chmod(self.vault_path, 0o600)
        except OSError:
            pass

    # --- Provider Multi-Key Pool ---
    @staticmethod
    def parse_api_keys(raw_input: str) -> list[str]:
        """Parse comma-, semicolon-, whitespace-, or numbered-list API keys cleanly without dropping backups."""
        import re as _re
        text = str(raw_input or "").strip()
        if not text:
            return []
        _LABEL_WORDS = {
            "key", "api", "apikey", "api_key", "token", "backup", "primary",
            "gemini", "groq", "openrouter", "nvidia", "huggingface", "kaggle",
            "openai", "anthropic", "claude", "mistral", "deepseek", "xai",
        }
        cleaned_lines: list[str] = []
        for line in text.replace("\r", "\n").splitlines():
            # Strip numbered bullets even when attached directly without spaces (e.g. 1.gsk_... or 2)AIza...)
            s = _re.sub(r"^\s*(?:\d{1,3}[.)\]\-:]|[-*•])\s*", "", line).strip()
            # Also strip leading label like "Gemini: gsk_..." or "Key 1: AIza..."
            s = _re.sub(r"^(?:[a-zA-Z_]{2,18}(?:\s*\d+)?\s*[:=]\s*)", "", s).strip()
            if s:
                cleaned_lines.append(s)
        joined = ",".join(cleaned_lines)
        raw_parts = _re.split(r"[,;\s]+", joined)
        out: list[str] = []
        for chunk in raw_parts:
            k = chunk.strip().strip("\"'")
            # Strip inline attached numbering like "1.gsk_..." after comma/space split
            k = _re.sub(r"^\d{1,3}[.)\]:\-](?=[A-Za-z_])", "", k)
            if not k or k.endswith(":"):
                continue
            low = k.lower().rstrip(":=")
            if low in _LABEL_WORDS or _re.match(r"^(?:key|api|token|backup)\d*[:=]?$", low):
                continue
            m_glued = _re.match(r"^(?:[a-zA-Z_]{2,16}\d*[:=])(.+)$", k)
            if m_glued:
                k = m_glued.group(1).strip()
            if len(k) < 10 and len(raw_parts) > 1:
                continue
            if len(k) >= 4 and k not in out:
                out.append(k)
        return out

    def add_provider_key(self, provider_id: str, api_key: str) -> list[str]:
        parsed = self.parse_api_keys(api_key)
        if not parsed:
            return [mask_secret(k) for k in self.get_provider_keys(provider_id)]
        data = self._load_data()
        keys: list[str] = data.setdefault("providers", {}).setdefault(provider_id, [])
        for clean in parsed:
            if clean not in keys:
                keys.append(clean)
        self._save_data(data)
        return [mask_secret(k) for k in keys]

    def remove_provider_key(self, provider_id: str, key_index: int) -> list[str]:
        data = self._load_data()
        keys: list[str] = list(data.get("providers", {}).get(provider_id, []))
        if 0 <= key_index < len(keys):
            keys.pop(key_index)
            data.setdefault("providers", {})[provider_id] = keys
            self._save_data(data)
        return [mask_secret(k) for k in keys]

    def set_provider_keys(self, provider_id: str, keys: list[str]) -> list[str]:
        cleaned = [k.strip() for k in keys if k and k.strip()]
        data = self._load_data()
        data.setdefault("providers", {})[provider_id] = list(dict.fromkeys(cleaned))
        self._save_data(data)
        return [mask_secret(k) for k in data["providers"][provider_id]]

    def get_provider_keys(self, provider_id: str) -> list[str]:
        data = self._load_data()
        return list(data.get("providers", {}).get(provider_id, []))

    def pick_healthy_key(self, provider_id: str) -> str | None:
        now = time.time()
        for key in self.get_provider_keys(provider_id):
            cooldown_until = self._cooldowns.get(f"{provider_id}:{key}", 0.0)
            if cooldown_until <= now:
                return key
        return None

    def mark_key_cooldown(self, provider_id: str, key: str, seconds: int = 60) -> None:
        self._cooldowns[f"{provider_id}:{key}"] = time.time() + max(5, seconds)

    # --- OAuth Sessions ---
    def set_oauth_token(self, provider_id: str, token_payload: dict[str, Any]) -> None:
        data = self._load_data()
        data.setdefault("oauth", {})[provider_id] = token_payload
        self._save_data(data)

    def get_oauth_token(self, provider_id: str) -> dict[str, Any] | None:
        return self._load_data().get("oauth", {}).get(provider_id)

    # --- Platform Integrations (Vercel, GitHub, Monetag, Unity Ads, itch.io, Search Console, etc.) ---
    def set_platform_secret(self, platform: str, values: dict[str, Any]) -> None:
        data = self._load_data()
        cur = data.setdefault("platforms", {}).setdefault(platform, {})
        for k, v in values.items():
            if v is not None and v != "":
                cur[k] = v.strip() if isinstance(v, str) else (json.dumps(v) if isinstance(v, (dict, list)) else str(v))
        self._save_data(data)

    def clear_platform_secret(self, platform: str, key: str = "") -> None:
        """Delete one key or an entire platform secret bucket cleanly."""
        data = self._load_data()
        plats = data.setdefault("platforms", {})
        if key:
            bucket = plats.get(platform)
            if isinstance(bucket, dict) and key in bucket:
                bucket.pop(key, None)
                if not bucket:
                    plats.pop(platform, None)
                self._save_data(data)
        elif platform in plats:
            plats.pop(platform, None)
            self._save_data(data)

    def get_platform_secret(self, platform: str) -> dict[str, str]:
        return dict(self._load_data().get("platforms", {}).get(platform, {}))

    def list_masked_summary(self) -> dict[str, Any]:
        data = self._load_data()
        return {
            "providers": {
                pid: [mask_secret(str(k)) for k in keys]
                for pid, keys in data.get("providers", {}).items()
            },
            "oauth_connected": [pid for pid, tok in data.get("oauth", {}).items() if tok.get("access_token")],
            "platforms_connected": {
                plat: {k: mask_secret(str(v)) for k, v in vals.items()}
                for plat, vals in data.get("platforms", {}).items()
                if vals
            },
        }


def mask_secret(secret: str) -> str:
    s = str(secret or "")
    if len(s) <= 8:
        return "*" * len(s)
    return f"{s[:4]}...{s[-4:]}"
