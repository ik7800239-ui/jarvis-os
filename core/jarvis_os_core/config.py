"""Built-in provider registry, themes (44 presets), languages, and MCP catalog for JarvisOS."""

from __future__ import annotations

import functools
import gzip
import json
import os
from pathlib import Path
from typing import Any

DATA_DIR = Path(os.environ.get("JARVIS_OS_HOME", Path.home() / ".jarvis-os"))
DB_PATH = DATA_DIR / "jarvis_os.db"
VAULT_PATH = DATA_DIR / "vault.json"
PLUGINS_DIR = DATA_DIR / "plugins"
MINIAPPS_DIR = DATA_DIR / "miniapps"
SKILLS_DIR = DATA_DIR / "skills"

BUILTIN_PROVIDERS: list[dict[str, Any]] = [
    {
        "id": "gemini",
        "name": "Google Gemini (AI Studio)",
        "short": "Gemini",
        "color": "#4285F4",
        "logo": "gemini",
        "protocol": "gemini",
        "auth_type": "api_key_or_oauth",
        "base_url": "https://generativelanguage.googleapis.com/v1beta",
        "models_url": "https://generativelanguage.googleapis.com/v1beta/models",
        "default_model": "gemini-2.5-flash",
        "fallback_models": [
            {"id": "gemini-2.5-flash", "name": "Gemini 2.5 Flash", "context": 1048576, "tools": True, "vision": True, "tier": "fast"},
            {"id": "gemini-2.5-pro", "name": "Gemini 2.5 Pro", "context": 1048576, "tools": True, "vision": True, "tier": "pro"},
            {"id": "gemini-2.5-flash-lite", "name": "Gemini 2.5 Flash Lite", "context": 1048576, "tools": True, "vision": True, "tier": "lite"},
        ],
        "priority": 1,
    },
    {
        "id": "google_oauth",
        "name": "Google Account OAuth (Gemini CLI)",
        "short": "Google OAuth",
        "color": "#0F9D58",
        "logo": "google",
        "protocol": "gemini_oauth",
        "auth_type": "oauth",
        "base_url": "https://generativelanguage.googleapis.com/v1beta",
        "models_url": "https://generativelanguage.googleapis.com/v1beta/models",
        "default_model": "gemini-2.5-flash",
        "fallback_models": [
            {"id": "gemini-2.5-flash", "name": "Gemini 2.5 Flash (OAuth)", "context": 1048576, "tools": True, "vision": True, "tier": "fast"},
            {"id": "gemini-2.5-pro", "name": "Gemini 2.5 Pro (OAuth)", "context": 1048576, "tools": True, "vision": True, "tier": "pro"},
        ],
        "priority": 2,
    },
    {
        "id": "groq",
        "name": "Groq Cloud (Ultra-Fast)",
        "short": "Groq",
        "color": "#F55036",
        "logo": "groq",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://api.groq.com/openai/v1",
        "models_url": "https://api.groq.com/openai/v1/models",
        "default_model": "llama-3.3-70b-versatile",
        "fallback_models": [
            {"id": "llama-3.3-70b-versatile", "name": "Llama 3.3 70B Versatile", "context": 131072, "tools": True, "vision": False, "tier": "pro"},
            {"id": "llama-3.1-8b-instant", "name": "Llama 3.1 8B Instant", "context": 131072, "tools": True, "vision": False, "tier": "lite"},
            {"id": "qwen/qwen3-32b", "name": "Qwen 3 32B", "context": 131072, "tools": True, "vision": False, "tier": "fast"},
        ],
        "priority": 3,
    },
    {
        "id": "openrouter",
        "name": "OpenRouter (All Models)",
        "short": "OpenRouter",
        "color": "#6366F1",
        "logo": "openrouter",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://openrouter.ai/api/v1",
        "models_url": "https://openrouter.ai/api/v1/models",
        "default_model": "deepseek/deepseek-chat-v3-0324:free",
        "fallback_models": [
            {"id": "deepseek/deepseek-chat-v3-0324:free", "name": "DeepSeek V3 (Free)", "context": 65536, "tools": True, "vision": False, "tier": "fast"},
            {"id": "deepseek/deepseek-r1:free", "name": "DeepSeek R1 (Free)", "context": 65536, "tools": False, "vision": False, "tier": "pro"},
            {"id": "qwen/qwen-2.5-coder-32b-instruct:free", "name": "Qwen 2.5 Coder 32B", "context": 32768, "tools": True, "vision": False, "tier": "pro"},
        ],
        "priority": 4,
    },
    {
        "id": "github_oauth",
        "name": "GitHub Models / Copilot OAuth",
        "short": "GitHub",
        "color": "#24292F",
        "logo": "github",
        "protocol": "openai",
        "auth_type": "oauth",
        "base_url": "https://models.inference.ai.azure.com",
        "models_url": "https://models.inference.ai.azure.com/models",
        "default_model": "gpt-4o",
        "fallback_models": [
            {"id": "gpt-4o", "name": "GPT-4o (GitHub)", "context": 128000, "tools": True, "vision": True, "tier": "pro"},
            {"id": "gpt-4o-mini", "name": "GPT-4o Mini (GitHub)", "context": 128000, "tools": True, "vision": True, "tier": "fast"},
        ],
        "priority": 5,
    },
    {
        "id": "anthropic",
        "name": "Anthropic Claude",
        "short": "Claude",
        "color": "#D97757",
        "logo": "anthropic",
        "protocol": "anthropic",
        "auth_type": "api_key",
        "base_url": "https://api.anthropic.com/v1",
        "models_url": "https://api.anthropic.com/v1/models",
        "default_model": "claude-sonnet-4-20250514",
        "fallback_models": [
            {"id": "claude-sonnet-4-20250514", "name": "Claude Sonnet 4", "context": 200000, "tools": True, "vision": True, "tier": "pro"},
            {"id": "claude-3-5-haiku-20241022", "name": "Claude 3.5 Haiku", "context": 200000, "tools": True, "vision": True, "tier": "fast"},
        ],
        "priority": 6,
    },
    {
        "id": "openai",
        "name": "OpenAI",
        "short": "OpenAI",
        "color": "#10A37F",
        "logo": "openai",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://api.openai.com/v1",
        "models_url": "https://api.openai.com/v1/models",
        "default_model": "gpt-4.1-mini",
        "fallback_models": [
            {"id": "gpt-4.1", "name": "GPT-4.1", "context": 1000000, "tools": True, "vision": True, "tier": "pro"},
            {"id": "gpt-4.1-mini", "name": "GPT-4.1 Mini", "context": 1000000, "tools": True, "vision": True, "tier": "fast"},
        ],
        "priority": 7,
    },
    {
        "id": "deepseek",
        "name": "DeepSeek API",
        "short": "DeepSeek",
        "color": "#4D6BFE",
        "logo": "deepseek",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://api.deepseek.com/v1",
        "models_url": "https://api.deepseek.com/v1/models",
        "default_model": "deepseek-chat",
        "fallback_models": [
            {"id": "deepseek-chat", "name": "DeepSeek V3 Chat", "context": 65536, "tools": True, "vision": False, "tier": "fast"},
            {"id": "deepseek-reasoner", "name": "DeepSeek R1 Reasoner", "context": 65536, "tools": False, "vision": False, "tier": "pro"},
        ],
        "priority": 8,
    },
    {
        "id": "mistral",
        "name": "Mistral / Codestral",
        "short": "Mistral",
        "color": "#FF7000",
        "logo": "mistral",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://api.mistral.ai/v1",
        "models_url": "https://api.mistral.ai/v1/models",
        "default_model": "codestral-latest",
        "fallback_models": [
            {"id": "codestral-latest", "name": "Codestral Latest", "context": 256000, "tools": True, "vision": False, "tier": "pro"},
            {"id": "mistral-small-latest", "name": "Mistral Small", "context": 32768, "tools": True, "vision": False, "tier": "fast"},
        ],
        "priority": 9,
    },
    {
        "id": "cerebras",
        "name": "Cerebras Inference",
        "short": "Cerebras",
        "color": "#EC4899",
        "logo": "cerebras",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://api.cerebras.ai/v1",
        "models_url": "https://api.cerebras.ai/v1/models",
        "default_model": "llama-3.3-70b",
        "fallback_models": [
            {"id": "llama-3.3-70b", "name": "Llama 3.3 70B", "context": 128000, "tools": True, "vision": False, "tier": "fast"},
        ],
        "priority": 10,
    },
    {
        "id": "together",
        "name": "Together AI",
        "short": "Together",
        "color": "#0EA5E9",
        "logo": "together",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://api.together.xyz/v1",
        "models_url": "https://api.together.xyz/v1/models",
        "default_model": "meta-llama/Llama-3.3-70B-Instruct-Turbo",
        "fallback_models": [
            {"id": "meta-llama/Llama-3.3-70B-Instruct-Turbo", "name": "Llama 3.3 70B Turbo", "context": 131072, "tools": True, "vision": False, "tier": "pro"},
        ],
        "priority": 11,
    },
    {
        "id": "huggingface",
        "name": "HuggingFace Inference",
        "short": "HuggingFace",
        "color": "#FFD21E",
        "logo": "huggingface",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://router.huggingface.co/v1",
        "models_url": "https://router.huggingface.co/v1/models",
        "default_model": "Qwen/Qwen2.5-Coder-32B-Instruct",
        "fallback_models": [
            {"id": "Qwen/Qwen2.5-Coder-32B-Instruct", "name": "Qwen 2.5 Coder 32B", "context": 32768, "tools": True, "vision": False, "tier": "pro"},
        ],
        "priority": 12,
    },
    {
        "id": "ollama",
        "name": "Ollama / Local Server",
        "short": "Ollama",
        "color": "#A3A3A3",
        "logo": "ollama",
        "protocol": "openai",
        "auth_type": "local",
        "base_url": "http://127.0.0.1:11434/v1",
        "models_url": "http://127.0.0.1:11434/api/tags",
        "default_model": "qwen2.5-coder:7b",
        "fallback_models": [
            {"id": "qwen2.5-coder:7b", "name": "Qwen 2.5 Coder 7B (Local)", "context": 32768, "tools": True, "vision": False, "tier": "fast"},
        ],
        "priority": 13,
    },
    {
        "id": "pollinations",
        "name": "Pollinations Free AI (Zero-Key)",
        "short": "Pollinations",
        "color": "#06B6D4",
        "logo": "pollinations",
        "protocol": "openai",
        "auth_type": "none",
        "base_url": "https://text.pollinations.ai/openai",
        "models_url": "https://text.pollinations.ai/models",
        "default_model": "openai",
        "fallback_models": [
            {"id": "openai", "name": "OpenAI GPT Zero-Key", "context": 32768, "tools": True, "vision": False, "tier": "fast"},
            {"id": "openai-fast", "name": "OpenAI Fast Zero-Key", "context": 32768, "tools": True, "vision": False, "tier": "fast"},
        ],
        "priority": 95,
    },
]

# 44 Built-in Themes matching complete Light & Dark palette variety
BUILTIN_THEMES: list[dict[str, str]] = [
    {"id": "jarvis_cyan", "name": "Jarvis Reactor", "mode": "dark", "bg": "#040814", "surface": "#0b1428", "accent": "#22d3ee", "text": "#f1f5f9"},
    {"id": "obsidian", "name": "Obsidian", "mode": "dark", "bg": "#09090b", "surface": "#18181b", "accent": "#38bdf8", "text": "#fafafa"},
    {"id": "midnight_aurora", "name": "Midnight Aurora", "mode": "dark", "bg": "#050b16", "surface": "#0e1a30", "accent": "#34d399", "text": "#ecfdf5"},
    {"id": "starry_night", "name": "Starry Night", "mode": "dark", "bg": "#0B1020", "surface": "#141B30", "accent": "#6366F1", "text": "#F8FAFC"},
    {"id": "amber_night", "name": "Amber Night", "mode": "dark", "bg": "#110d07", "surface": "#1f180e", "accent": "#f59e0b", "text": "#fef3c7"},
    {"id": "nord", "name": "Nord", "mode": "dark", "bg": "#2e3440", "surface": "#3b4252", "accent": "#88c0d0", "text": "#eceff4"},
    {"id": "dracula", "name": "Dracula", "mode": "dark", "bg": "#282a36", "surface": "#343746", "accent": "#bd93f9", "text": "#f8f8f2"},
    {"id": "discord", "name": "Discord Dark", "mode": "dark", "bg": "#1e1f22", "surface": "#2b2d31", "accent": "#5865f2", "text": "#f2f3f5"},
    {"id": "porcelain", "name": "Porcelain", "mode": "light", "bg": "#f8fafc", "surface": "#ffffff", "accent": "#0284c7", "text": "#0f172a"},
    {"id": "lavender", "name": "Lavender", "mode": "light", "bg": "#f5f3ff", "surface": "#ffffff", "accent": "#7c3aed", "text": "#1e1b4b"},
    {"id": "sky", "name": "Sky", "mode": "light", "bg": "#f0f9ff", "surface": "#ffffff", "accent": "#0ea5e9", "text": "#0c4a6e"},
    {"id": "tokyo_night", "name": "Tokyo Night", "mode": "dark", "bg": "#1a1b26", "surface": "#24283b", "accent": "#7aa2f7", "text": "#c0caf5"},
    {"id": "catppuccin_mocha", "name": "Catppuccin Mocha", "mode": "dark", "bg": "#1e1e2e", "surface": "#313244", "accent": "#cba6f7", "text": "#cdd6f4"},
    {"id": "catppuccin_latte", "name": "Catppuccin Latte", "mode": "light", "bg": "#eff1f5", "surface": "#ffffff", "accent": "#1e66f5", "text": "#4c4f69"},
    {"id": "gruvbox_dark", "name": "Gruvbox Dark", "mode": "dark", "bg": "#282828", "surface": "#3c3836", "accent": "#fabd2f", "text": "#ebdbb2"},
    {"id": "gruvbox_light", "name": "Gruvbox Light", "mode": "light", "bg": "#fbf1c7", "surface": "#f9f5d7", "accent": "#d65d0e", "text": "#3c3836"},
    {"id": "solarized_dark", "name": "Solarized Dark", "mode": "dark", "bg": "#002b36", "surface": "#073642", "accent": "#2aa198", "text": "#eee8d5"},
    {"id": "solarized_light", "name": "Solarized Light", "mode": "light", "bg": "#fdf6e3", "surface": "#eee8d5", "accent": "#268bd2", "text": "#073642"},
    {"id": "one_dark", "name": "One Dark Pro", "mode": "dark", "bg": "#21252b", "surface": "#282c34", "accent": "#61afef", "text": "#abb2bf"},
    {"id": "monokai", "name": "Monokai", "mode": "dark", "bg": "#272822", "surface": "#383830", "accent": "#a6e22e", "text": "#f8f8f2"},
    {"id": "synthwave", "name": "Synthwave 84", "mode": "dark", "bg": "#1a1026", "surface": "#26173a", "accent": "#ff2a85", "text": "#fce7f3"},
    {"id": "cyber_neon", "name": "Cyber Neon", "mode": "dark", "bg": "#06080f", "surface": "#101626", "accent": "#00f5d4", "text": "#e0fbfc"},
    {"id": "crimson_iron", "name": "Crimson Iron", "mode": "dark", "bg": "#14070a", "surface": "#260d14", "accent": "#f43f5e", "text": "#ffe4e6"},
    {"id": "emerald_matrix", "name": "Emerald Matrix", "mode": "dark", "bg": "#03100a", "surface": "#072015", "accent": "#10b981", "text": "#d1fae5"},
    {"id": "deep_ocean", "name": "Deep Ocean", "mode": "dark", "bg": "#07131e", "surface": "#0e2236", "accent": "#06b6d4", "text": "#e0f2fe"},
    {"id": "graphite", "name": "Graphite Slate", "mode": "dark", "bg": "#121417", "surface": "#1e2228", "accent": "#60a5fa", "text": "#e5e7eb"},
    {"id": "goku_ui", "name": "Ultra Instinct", "mode": "dark", "bg": "#070b17", "surface": "#121b33", "accent": "#93c5fd", "text": "#f8fafc"},
    {"id": "saiyan_gold", "name": "Super Saiyan", "mode": "dark", "bg": "#120f05", "surface": "#231d09", "accent": "#facc15", "text": "#fef9c3"},
    {"id": "kanagawa", "name": "Kanagawa", "mode": "dark", "bg": "#1f1f28", "surface": "#2a2a37", "accent": "#7e9cd8", "text": "#dcd7ba"},
    {"id": "rose_pine", "name": "Rose Pine", "mode": "dark", "bg": "#191724", "surface": "#1f1d2e", "accent": "#ebbcba", "text": "#e0def4"},
    {"id": "rose_pine_dawn", "name": "Rose Pine Dawn", "mode": "light", "bg": "#faf4ed", "surface": "#fffaf3", "accent": "#d7827e", "text": "#575279"},
    {"id": "mint_frost", "name": "Mint Frost", "mode": "light", "bg": "#ecfdf5", "surface": "#ffffff", "accent": "#059669", "text": "#064e3b"},
    {"id": "paper_ink", "name": "Paper & Ink", "mode": "light", "bg": "#f5f5f4", "surface": "#ffffff", "accent": "#1c1917", "text": "#1c1917"},
    {"id": "sunset_coral", "name": "Sunset Coral", "mode": "dark", "bg": "#180c14", "surface": "#291421", "accent": "#fb7185", "text": "#fff1f2"},
    {"id": "cobalt", "name": "Cobalt2", "mode": "dark", "bg": "#193549", "surface": "#1f4662", "accent": "#ffc600", "text": "#ffffff"},
    {"id": "material_ocean", "name": "Material Ocean", "mode": "dark", "bg": "#0f111a", "surface": "#181c2b", "accent": "#82aaff", "text": "#a6accd"},
    {"id": "ayu_dark", "name": "Ayu Dark", "mode": "dark", "bg": "#0b0e14", "surface": "#131721", "accent": "#e6b450", "text": "#bfbdb6"},
    {"id": "ayu_light", "name": "Ayu Light", "mode": "light", "bg": "#fafafa", "surface": "#ffffff", "accent": "#ff9940", "text": "#5c6166"},
    {"id": "horizon", "name": "Horizon", "mode": "dark", "bg": "#1c1e26", "surface": "#232530", "accent": "#e95678", "text": "#d5d8da"},
    {"id": "everforest", "name": "Everforest", "mode": "dark", "bg": "#272e33", "surface": "#2e383c", "accent": "#a7c080", "text": "#d3c6aa"},
    {"id": "moonlight", "name": "Moonlight", "mode": "dark", "bg": "#1e2030", "surface": "#222436", "accent": "#82aaff", "text": "#c8d3f5"},
    {"id": "peach_cream", "name": "Peach Cream", "mode": "light", "bg": "#fff7ed", "surface": "#ffffff", "accent": "#ea580c", "text": "#431407"},
    {"id": "indigo_pulse", "name": "Indigo Pulse", "mode": "dark", "bg": "#0b0a1a", "surface": "#151333", "accent": "#a855f7", "text": "#f3e8ff"},
    {"id": "onyx_amoled", "name": "OLED Pure Black", "mode": "dark", "bg": "#000000", "surface": "#0b0f19", "accent": "#22d3ee", "text": "#f8fafc"},
]

BUILTIN_AGENTS: list[dict[str, Any]] = [
    {
        "id": "antigravity",
        "name": "Antigravity Agent",
        "short": "Antigravity",
        "kind": "native_oauth",
        "tagline": "Google OAuth + Own Models (Gemini Hydrogen/Helium) + Live 5h/7d Limits & Quotas",
        "color": "#6366F1",
        "auth_url": "",
        "supports_oauth": True,
        "auth_type": "google_oauth_or_cli",
        "provider_hint": "antigravity",
        "cli": "agy",
    },
    {
        "id": "aider",
        "name": "Aider Coding Engine",
        "short": "Aider",
        "kind": "open_source",
        "tagline": "Open-Source CLI / Built-in BYOK API Brain (Repo-Map + edit_file + terminal tests)",
        "color": "#10B981",
        "auth_url": "",
        "supports_oauth": False,
        "auth_type": "api_key",
        "provider_hint": "openrouter",
        "cli": "aider",
    },
    {
        "id": "opencode",
        "name": "OpenCode Harness",
        "short": "OpenCode",
        "kind": "open_source",
        "tagline": "Open-Source Multi-Provider CLI / Built-in BYOK loop (Groq / DeepSeek / OpenRouter)",
        "color": "#22D3EE",
        "auth_url": "",
        "supports_oauth": False,
        "auth_type": "api_key",
        "provider_hint": "groq",
        "cli": "opencode",
    },
    {
        "id": "claude_code",
        "name": "Claude Code",
        "short": "Claude Code",
        "kind": "open_source",
        "tagline": "Anthropic API or local `claude` CLI architectural coding harness",
        "color": "#D97757",
        "auth_url": "https://console.anthropic.com/settings/keys",
        "supports_oauth": False,
        "auth_type": "api_key_or_cli",
        "provider_hint": "anthropic",
        "cli": "claude",
    },
    {
        "id": "codex",
        "name": "Codex Harness",
        "short": "Codex",
        "kind": "open_source",
        "tagline": "Open-Source OpenAI CLI (`codex`) or Built-in BYOK workspace agent",
        "color": "#10A37F",
        "auth_url": "https://platform.openai.com/api-keys",
        "supports_oauth": False,
        "auth_type": "api_key_or_cli",
        "provider_hint": "openai",
        "cli": "codex",
    },
    {
        "id": "gemini_cli",
        "name": "Gemini CLI",
        "short": "Gemini CLI",
        "kind": "open_source",
        "tagline": "Open-Source Google `gemini` CLI / OAuth & Gemini API coding harness",
        "color": "#4285F4",
        "auth_url": "",
        "supports_oauth": True,
        "auth_type": "google_oauth_or_cli",
        "provider_hint": "google_oauth",
        "cli": "gemini",
    },
]

BUILTIN_MCP_PACKS: list[dict[str, Any]] = [
    {"id": "jarvis_mcp", "name": "JarvisOS Core Control", "tools_count": 67, "builtin": True, "enabled": True, "transport": "builtin", "auth_type": "none"},
    {"id": "browser_mcp", "name": "Autonomous Browser Controller", "tools_count": 18, "builtin": True, "enabled": True, "transport": "builtin", "auth_type": "none"},
    {"id": "terminal_mcp", "name": "PTY Shell & Background Tasks", "tools_count": 6, "builtin": True, "enabled": True, "transport": "builtin", "auth_type": "none"},
    {"id": "notes_mcp", "name": "Notes & To-Do Manager", "tools_count": 9, "builtin": True, "enabled": True, "transport": "builtin", "auth_type": "none"},
    {"id": "theme_mcp", "name": "Theme & Pet Studio Engine", "tools_count": 12, "builtin": True, "enabled": True, "transport": "builtin", "auth_type": "none"},
    {"id": "language_mcp", "name": "Multi-Language Localization", "tools_count": 14, "builtin": True, "enabled": True, "transport": "builtin", "auth_type": "none"},
    {"id": "custom_plugin_mcp", "name": "Custom Plugins & Skills", "tools_count": 12, "builtin": True, "enabled": True, "transport": "builtin", "auth_type": "none"},
    {"id": "mini_app_mcp", "name": "Mini-Apps Runtime Host", "tools_count": 19, "builtin": True, "enabled": True, "transport": "builtin", "auth_type": "none"},
    {"id": "checkpoints_mcp", "name": "Project Checkpoints & Backups", "tools_count": 4, "builtin": True, "enabled": True, "transport": "builtin", "auth_type": "none"},
    {"id": "android_automation_mcp", "name": "Android UI Automation & Screen", "tools_count": 12, "builtin": True, "enabled": True, "transport": "builtin", "auth_type": "none"},
    # Zero-Auth Open HTTP MCPs (Instant Live Connect - Jarvis AI Parity)
    {"id": "context7", "name": "Context7 Docs (Zero-Auth)", "tools_count": 4, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.context7.com/mcp", "auth_type": "none"},
    {"id": "cloudflare_docs", "name": "Cloudflare Docs (Zero-Auth)", "tools_count": 4, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://docs.mcp.cloudflare.com/mcp", "auth_type": "none"},
    {"id": "exa", "name": "Exa AI Search (Zero-Auth)", "tools_count": 6, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.exa.ai/mcp", "auth_type": "none"},
    {"id": "deepwiki", "name": "DeepWiki GitHub Q&A (Zero-Auth)", "tools_count": 4, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.deepwiki.com/mcp", "auth_type": "none"},
    {"id": "gitmcp", "name": "GitMCP Repo Docs (Zero-Auth)", "tools_count": 4, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://gitmcp.io/docs", "auth_type": "none"},
    {"id": "firecrawl", "name": "Firecrawl Web Scraper (Zero-Auth)", "tools_count": 6, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.firecrawl.dev/mcp", "auth_type": "none"},
    # Cloud OAuth 2.1 / RFC 7591 & Token MCPs (Jarvis AI Preset Store)
    {"id": "github", "name": "GitHub MCP (OAuth / PAT)", "tools_count": 40, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://api.githubcopilot.com/mcp/", "auth_type": "oauth_or_token", "oauth_url": "https://github.com/login/device"},
    {"id": "vercel", "name": "Vercel Deploy MCP (OAuth)", "tools_count": 100, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.vercel.com/", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.vercel.com/"},
    {"id": "stitch", "name": "Google Stitch UI Design MCP (OAuth)", "tools_count": 18, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://stitch.googleapis.com/mcp", "auth_type": "google_oauth", "oauth_url": "google_oauth"},
    {"id": "google_search_console", "name": "Google Search Console & Analytics (OAuth)", "tools_count": 12, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://searchconsole.googleapis.com/$discovery/rest", "auth_type": "google_oauth", "oauth_url": "google_oauth"},
    {"id": "google_drive", "name": "Google Workspace (Drive / YouTube / Gmail)", "tools_count": 16, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://www.googleapis.com/drive/v3", "auth_type": "google_oauth", "oauth_url": "google_oauth"},
    {"id": "notion", "name": "Notion Workspace MCP (OAuth)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.notion.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.notion.com/mcp"},
    {"id": "linear", "name": "Linear Issues MCP (OAuth)", "tools_count": 15, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.linear.app/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.linear.app/mcp"},
    {"id": "figma", "name": "Figma Design MCP (OAuth / Token)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.figma.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.figma.com/mcp"},
    {"id": "canva", "name": "Canva Design Studio MCP (OAuth)", "tools_count": 12, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.canva.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.canva.com/mcp"},
    {"id": "huggingface", "name": "HuggingFace Models & Spaces MCP (OAuth)", "tools_count": 18, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://huggingface.co/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://huggingface.co/mcp"},
    {"id": "supabase", "name": "Supabase Postgres & Edge MCP (OAuth)", "tools_count": 20, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.supabase.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.supabase.com/mcp"},
    {"id": "stripe", "name": "Stripe Payments & Invoices MCP (OAuth)", "tools_count": 16, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.stripe.com/", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.stripe.com/"},
    {"id": "atlassian", "name": "Atlassian Jira & Confluence MCP (OAuth)", "tools_count": 20, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.atlassian.com/v1/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.atlassian.com/v1/mcp"},
    {"id": "sentry", "name": "Sentry Crash Traces MCP (OAuth)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.sentry.dev/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.sentry.dev/mcp"},
    {"id": "paypal", "name": "PayPal Invoices & Orders MCP (OAuth)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.paypal.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.paypal.com/mcp"},
    {"id": "cloudflare", "name": "Cloudflare Workers & R2 MCP (OAuth)", "tools_count": 22, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://bindings.mcp.cloudflare.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://bindings.mcp.cloudflare.com/mcp"},
    {"id": "neon", "name": "Neon Serverless Postgres MCP (OAuth)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.neon.tech/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.neon.tech/mcp"},
    {"id": "prisma", "name": "Prisma Postgres MCP (OAuth)", "tools_count": 12, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.prisma.io/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.prisma.io/mcp"},
    {"id": "netlify", "name": "Netlify Deploy & Env MCP (OAuth)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://netlify-mcp.netlify.app/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://netlify-mcp.netlify.app/mcp"},
    {"id": "posthog", "name": "PostHog Analytics MCP (OAuth)", "tools_count": 12, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.posthog.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.posthog.com/mcp"},
    {"id": "grafana", "name": "Grafana Dashboards & Loki MCP (OAuth)", "tools_count": 16, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.grafana.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.grafana.com/mcp"},
    {"id": "honeycomb", "name": "Honeycomb Tracing & SLOs MCP (OAuth)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.honeycomb.io/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.honeycomb.io/mcp"},
    {"id": "clickup", "name": "ClickUp Tasks & Docs MCP (OAuth)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.clickup.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.clickup.com/mcp"},
    {"id": "monday", "name": "Monday.com Boards MCP (OAuth)", "tools_count": 12, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.monday.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.monday.com/mcp"},
    {"id": "asana", "name": "Asana Projects MCP (OAuth)", "tools_count": 12, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.asana.com/sse", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.asana.com/sse"},
    {"id": "todoist", "name": "Todoist Tasks MCP (OAuth)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://ai.todoist.net/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://ai.todoist.net/mcp"},
    {"id": "intercom", "name": "Intercom Conversations MCP (OAuth)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.intercom.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.intercom.com/mcp"},
    {"id": "zapier", "name": "Zapier 7,000+ Apps MCP (OAuth)", "tools_count": 20, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.zapier.com/api/mcp/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.zapier.com/api/mcp/mcp"},
    {"id": "square", "name": "Square Commerce & Orders MCP (OAuth)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.squareup.com/sse", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.squareup.com/sse"},
    {"id": "webflow", "name": "Webflow Sites & CMS MCP (OAuth)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.webflow.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.webflow.com/mcp"},
    {"id": "apify", "name": "Apify Actors & Scrapers MCP (OAuth)", "tools_count": 16, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.apify.com/", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.apify.com/"},
    {"id": "tavily", "name": "Tavily AI Web Research MCP (OAuth)", "tools_count": 6, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.tavily.com/mcp/", "auth_type": "oauth_or_token", "oauth_url": "https://app.tavily.com/home"},
    {"id": "slack", "name": "Slack Workspace MCP (OAuth)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://slack.com/api", "auth_type": "oauth_or_token", "oauth_url": "https://slack.com/oauth/v2/authorize"},
    {"id": "hubspot_mcp", "name": "HubSpot CRM MCP (OAuth)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.hubspot.com/anthropic", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.hubspot.com/anthropic"},
    {"id": "box", "name": "Box Cloud Files MCP (OAuth)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.box.com/", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.box.com/"},
    {"id": "render", "name": "Render Cloud Hosting MCP (OAuth)", "tools_count": 12, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.render.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.render.com/mcp"},
]

PET_PRESETS: list[dict[str, Any]] = [
    {"id": "none", "name": "Hidden (No Pet)", "color": "#64748b", "aura": "#64748b"},
    {"id": "goku", "name": "Goku (Saiyan Aura)", "color": "#f97316", "aura": "#facc15", "hair": "spiky", "quote": "Kamehameha! Coding power over 9000!"},
    {"id": "goku_ui", "name": "Goku Ultra Instinct", "color": "#cbd5e1", "aura": "#60a5fa", "hair": "spiky", "quote": "Zero latency mode active."},
    {"id": "mist", "name": "Mist (Cute Ghost)", "color": "#e2e8f0", "aura": "#93c5fd", "hair": "mist", "quote": "Boo! Always here."},
    {"id": "orb_bot", "name": "Jarvis Orb Buddy", "color": "#22d3ee", "aura": "#3b82f6", "hair": "none", "quote": "Ready, bhai!"},
    {"id": "cyber_cat", "name": "Cyber Neko", "color": "#a855f7", "aura": "#ec4899", "hair": "ears", "quote": "Bugs hunted successfully."},
]

LANGUAGE_CATALOG: dict[str, dict[str, str]] = {
    "en": {"app_title": "JarvisOS", "new_chat": "New Chat", "send": "Send", "settings": "Settings", "connect": "Connect"},
    "hinglish": {"app_title": "JarvisOS (Bhai Mode)", "new_chat": "Nayi Chat", "send": "Bhejo", "settings": "Settings", "connect": "Connect Karo"},
    "hi": {"app_title": "जार्विस ओएस", "new_chat": "नई चैट", "send": "भेजें", "settings": "सेटिंग्स", "connect": "कनेक्ट करें"},
}


@functools.lru_cache(maxsize=1)
def load_full_provider_catalog() -> list[dict[str, Any]]:
    """Load the pre-listed 330+ multi-provider & 10,300+ model catalog cleanly from gzipped JSON."""
    cat_path = Path(__file__).with_name("providers_catalog.json.gz")
    if cat_path.is_file():
        try:
            with gzip.open(cat_path, "rt", encoding="utf-8") as fh:
                data = json.load(fh)
            if isinstance(data, list) and data:
                by_id = {str(item.get("id") or ""): item for item in data if isinstance(item, dict) and item.get("id")}
                merged = list(data)
                for bp in BUILTIN_PROVIDERS:
                    if bp.get("id") and bp["id"] not in by_id:
                        merged.append(bp)
                return merged
        except Exception:
            pass
    return BUILTIN_PROVIDERS


def get_catalog_stats() -> dict[str, int]:
    catalog = load_full_provider_catalog()
    return {
        "providers": len(catalog),
        "models": sum(len(p.get("models") or p.get("fallback_models") or []) for p in catalog),
    }


@functools.lru_cache(maxsize=1)
def load_full_mcp_catalog() -> list[dict[str, Any]]:
    """Load the compressed 1,200+ official MCP server catalog with curated packs first."""
    cat_path = Path(__file__).with_name("mcp_catalog.json.gz")
    if cat_path.is_file():
        try:
            with gzip.open(cat_path, "rt", encoding="utf-8") as fh:
                data = json.load(fh)
            if isinstance(data, list) and data:
                return data
        except Exception:
            pass
    return BUILTIN_MCP_PACKS
