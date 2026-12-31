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
        "default_model": "gemini-flash-lite-latest",
        "fallback_models": [
            {"id": "gemini-flash-lite-latest", "name": "Gemini Flash-Lite Latest", "context": 1048576, "tools": True, "vision": True, "tier": "lite"},
            {"id": "gemini-3.5-flash-lite", "name": "Gemini 3.5 Flash Lite", "context": 1048576, "tools": True, "vision": True, "tier": "lite"},
            {"id": "gemini-3.5-flash", "name": "Gemini 3.5 Flash", "context": 1048576, "tools": True, "vision": True, "tier": "fast"},
            {"id": "gemini-flash-latest", "name": "Gemini Flash Latest", "context": 1048576, "tools": True, "vision": True, "tier": "fast"},
            {"id": "gemini-3.1-pro-preview", "name": "Gemini 3.1 Pro Preview", "context": 1048576, "tools": True, "vision": True, "tier": "pro"},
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
        "default_model": "gemini-flash-lite-latest",
        "fallback_models": [
            {"id": "gemini-flash-lite-latest", "name": "Gemini Flash-Lite Latest (OAuth)", "context": 1048576, "tools": True, "vision": True, "tier": "lite"},
            {"id": "gemini-3.5-flash", "name": "Gemini 3.5 Flash (OAuth)", "context": 1048576, "tools": True, "vision": True, "tier": "fast"},
            {"id": "gemini-flash-latest", "name": "Gemini Flash Latest (OAuth)", "context": 1048576, "tools": True, "vision": True, "tier": "fast"},
            {"id": "gemini-3.1-pro-preview", "name": "Gemini 3.1 Pro Preview (OAuth)", "context": 1048576, "tools": True, "vision": True, "tier": "pro"},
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
        "default_model": "openai/gpt-oss-20b",
        "fallback_models": [
            {"id": "openai/gpt-oss-20b", "name": "GPT OSS 20B", "context": 131072, "tools": True, "vision": False, "tier": "fast"},
            {"id": "openai/gpt-oss-120b", "name": "GPT OSS 120B", "context": 131072, "tools": True, "vision": False, "tier": "pro"},
            {"id": "qwen/qwen3.8-27b", "name": "Qwen 3.8 27B", "context": 131072, "tools": True, "vision": True, "tier": "pro"},
            {"id": "qwen/qwen3-32b", "name": "Qwen 3 32B", "context": 131072, "tools": True, "vision": False, "tier": "fast"},
            {"id": "llama-3.1-8b-instant", "name": "Llama 3.1 8B Instant", "context": 131072, "tools": True, "vision": False, "tier": "lite"},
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
        "default_model": "openrouter/free",
        "fallback_models": [
            {"id": "openrouter/free", "name": "OpenRouter: Free Models Router", "context": 200000, "tools": True, "vision": True, "tier": "fast"},
            {"id": "recursive/flint-v1.1:free", "name": "Recursive: Flint v1.1 (Free)", "context": 131072, "tools": True, "vision": False, "tier": "fast"},
            {"id": "liquid/lfm-3-1.7b:free", "name": "Liquid: LFM-3 1.7B (Free)", "context": 32768, "tools": True, "vision": False, "tier": "lite"},
            {"id": "nvidia/nemotron-3.5-lightning:free", "name": "NVIDIA: Nemotron 3.5 Lightning (Free)", "context": 131072, "tools": True, "vision": False, "tier": "fast"},
            {"id": "google/gemma-4-26b-a4b-it:free", "name": "Google: Gemma 4 26B A4B (Free)", "context": 262144, "tools": True, "vision": True, "tier": "fast"},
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
        "name": "Ollama / Local Server (4GB+ RAM)",
        "short": "Ollama",
        "color": "#A3A3A3",
        "logo": "ollama",
        "protocol": "openai",
        "auth_type": "local",
        "base_url": "http://127.0.0.1:11434/v1",
        "models_url": "http://127.0.0.1:11434/api/tags",
        "default_model": "qwen2.5:3b",
        "fallback_models": [
            {"id": "qwen2.5:3b", "name": "Qwen 2.5 3B (4GB RAM Safe)", "context": 32768, "tools": True, "vision": False, "tier": "fast"},
            {"id": "qwen2.5-coder:3b", "name": "Qwen 2.5 Coder 3B (4GB RAM)", "context": 32768, "tools": True, "vision": False, "tier": "fast"},
            {"id": "qwen2.5:1.5b", "name": "Qwen 2.5 1.5B (2GB-4GB RAM)", "context": 32768, "tools": True, "vision": False, "tier": "fast"},
            {"id": "llama3.2:3b", "name": "Llama 3.2 3B (4GB RAM Tools)", "context": 32768, "tools": True, "vision": False, "tier": "fast"},
            {"id": "gemma2:2b", "name": "Gemma 2 2B (3GB-4GB RAM)", "context": 8192, "tools": False, "vision": False, "tier": "fast"},
            {"id": "qwen2.5-coder:7b", "name": "Qwen 2.5 Coder 7B (8GB+ RAM)", "context": 32768, "tools": True, "vision": False, "tier": "fast"},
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
    {
        "id": "xai",
        "name": "xAI Grok",
        "short": "Grok",
        "color": "#0F172A",
        "logo": "xai",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://api.x.ai/v1",
        "models_url": "https://api.x.ai/v1/models",
        "default_model": "grok-3-mini",
        "fallback_models": [
            {"id": "grok-3", "name": "Grok 3", "context": 131072, "tools": True, "vision": True, "tier": "pro"},
            {"id": "grok-3-mini", "name": "Grok 3 Mini", "context": 131072, "tools": True, "vision": False, "tier": "fast"},
        ],
        "priority": 7,
    },
    {
        "id": "nvidia",
        "name": "NVIDIA NIM Inference",
        "short": "NVIDIA",
        "color": "#76B900",
        "logo": "nvidia",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://integrate.api.nvidia.com/v1",
        "models_url": "https://integrate.api.nvidia.com/v1/models",
        "default_model": "meta/llama-3.3-70b-instruct",
        "fallback_models": [
            {"id": "meta/llama-3.3-70b-instruct", "name": "Llama 3.3 70B Instruct", "context": 131072, "tools": True, "vision": False, "tier": "pro"},
            {"id": "nvidia/nemotron-3.5-lightning-30b-a3b", "name": "Nemotron 3.5 Lightning", "context": 262144, "tools": True, "vision": False, "tier": "fast"},
        ],
        "priority": 8,
    },
    {
        "id": "perplexity",
        "name": "Perplexity Sonar",
        "short": "Perplexity",
        "color": "#20B2AA",
        "logo": "perplexity",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://api.perplexity.ai",
        "models_url": "",
        "default_model": "sonar-pro",
        "fallback_models": [
            {"id": "sonar-pro", "name": "Sonar Pro Search", "context": 127072, "tools": False, "vision": False, "tier": "pro"},
            {"id": "sonar", "name": "Sonar Fast", "context": 127072, "tools": False, "vision": False, "tier": "fast"},
        ],
        "priority": 14,
    },
    {
        "id": "cohere",
        "name": "Cohere Command",
        "short": "Cohere",
        "color": "#39594D",
        "logo": "cohere",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://api.cohere.ai/compatibility/v1",
        "models_url": "https://api.cohere.ai/compatibility/v1/models",
        "default_model": "command-a-03-2025",
        "fallback_models": [
            {"id": "command-a-03-2025", "name": "Command A", "context": 256000, "tools": True, "vision": False, "tier": "pro"},
        ],
        "priority": 15,
    },
    {
        "id": "sambanova",
        "name": "SambaNova Cloud",
        "short": "SambaNova",
        "color": "#EE5D1A",
        "logo": "sambanova",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://api.sambanova.ai/v1",
        "models_url": "https://api.sambanova.ai/v1/models",
        "default_model": "Meta-Llama-3.3-70B-Instruct",
        "fallback_models": [
            {"id": "Meta-Llama-3.3-70B-Instruct", "name": "Llama 3.3 70B", "context": 131072, "tools": True, "vision": False, "tier": "fast"},
        ],
        "priority": 16,
    },
    {
        "id": "fireworks-ai",
        "name": "Fireworks AI",
        "short": "Fireworks",
        "color": "#6D28D9",
        "logo": "fireworks",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://api.fireworks.ai/inference/v1",
        "models_url": "https://api.fireworks.ai/inference/v1/models",
        "default_model": "accounts/fireworks/routers/kimi-latest",
        "fallback_models": [
            {"id": "accounts/fireworks/routers/kimi-latest", "name": "Kimi Latest", "context": 1048576, "tools": True, "vision": True, "tier": "pro"},
        ],
        "priority": 17,
    },
    {
        "id": "deepinfra",
        "name": "DeepInfra Inference",
        "short": "DeepInfra",
        "color": "#2563EB",
        "logo": "deepinfra",
        "protocol": "openai",
        "auth_type": "api_key",
        "base_url": "https://api.deepinfra.com/v1/openai",
        "models_url": "https://api.deepinfra.com/v1/openai/models",
        "default_model": "meta-llama/Llama-3.3-70B-Instruct",
        "fallback_models": [
            {"id": "meta-llama/Llama-3.3-70B-Instruct", "name": "Llama 3.3 70B", "context": 131072, "tools": True, "vision": False, "tier": "fast"},
        ],
        "priority": 18,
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
    {"id": "jarvis_ai", "name": "JARVIS AI Companion MCP (Voice / Orb / Screen Control)", "tools_count": 7, "builtin": False, "enabled": True, "transport": "companion_mcp", "command_or_url": "mcp://com.example.jarvis.auth.provider", "auth_type": "companion", "oauth_url": "com.example.jarvis", "pricing_tier": "free", "category": "ai", "description": "Mutual 1-Tap MCP link to companion JARVIS AI APK (Voice TTS, Floating Orb, Device/Accessibility Automation, CineForge 3D & Google/YT Auth Sync)."},
    {"id": "kaggle", "name": "Kaggle Notebooks, GPU Kernels & Datasets MCP", "tools_count": 7, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "kaggle://api/v1", "auth_type": "oauth_or_token", "oauth_url": "https://www.kaggle.com/settings/account", "pricing_tier": "daily_free", "category": "ai", "description": "Official Kaggle REST API v1 MCP (List/Pull/Push GPU Notebooks & Kernels, Output Fetch, Datasets & Competitions via KGAT_ Token or kaggle.json)."},
    {"id": "colab", "name": "Google Colab GPU & Notebook Bridge MCP", "tools_count": 4, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "colab://tunnel", "auth_type": "oauth_or_token", "oauth_url": "https://colab.research.google.com/", "pricing_tier": "daily_free", "category": "ai", "description": "1-Tap Google Colab T4 GPU / Notebook MCP Bridge (Copy 1-cell Flask/MCP/Ollama Cloudflare tunnel script & paste tunnel HTTPS URL to connect)."},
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
    {"id": "huggingface", "name": "HuggingFace Models & Spaces MCP (OAuth)", "tools_count": 18, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://huggingface.co/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://huggingface.co/mcp", "pricing_tier": "daily_free", "category": "ai", "description": "HuggingFace Hub & ZeroGPU Spaces MCP (Requires Chrome Sign-In or HF Token — free daily inference quota)."},
    {"id": "fal", "name": "fal.ai Video & Image MCP (OAuth — Wan/Kling/Veo/LTX)", "tools_count": 12, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.fal.ai/mcp-relay", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.fal.ai/mcp-relay"},
    {"id": "replicate", "name": "Replicate Video & AI MCP (OAuth — Wan2.2/LTX)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.replicate.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.replicate.com/mcp"},
    {"id": "runway", "name": "Runway Gen-3/Gen-4 Video MCP (OAuth)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.runwayml.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.runwayml.com/mcp"},
    {"id": "higgsfield", "name": "Higgsfield Cinema Video MCP (OAuth)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.higgsfield.ai/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.higgsfield.ai/mcp"},
    {"id": "hfspace_video", "name": "HuggingFace ZeroGPU Video & FLUX MCP (@llmindset/mcp-hfspace — Daily Free)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "stdio", "command_or_url": "npx -y @llmindset/mcp-hfspace --work-dir=/sdcard/Download zerogpu-aoti/wan2-2-fp8da-aoti-faster multimodalart/wan2-1-fast Lightricks/ltx-video-distilled zai-org/CogVideoX-2B-Space black-forest-labs/FLUX.1-schnell", "auth_type": "none", "oauth_url": "", "pricing_tier": "daily_free", "category": "video", "description": "Daily Free ZeroGPU Video & Image Spaces (Wan 2.2, Wan 2.1, LTX-Video Distilled, CogVideoX-2B, FLUX.1-schnell) via Termux/PC stdio bridge."},
    {"id": "pixverse", "name": "PixVerse V7 Video MCP (Daily Free Credits)", "tools_count": 12, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.pixverse.ai/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.pixverse.ai/mcp", "pricing_tier": "daily_free", "category": "video", "description": "Official PixVerse V7/V6 AI Video MCP (Text-to-Video, Image-to-Video, Fusion, Extend) — Daily free credits via Chrome OAuth Sign-In or platform.pixverse.ai API key."},
    {"id": "pollinations_hosted", "name": "Pollinations Hosted AI MCP (Daily Free Pollen — Veo/Wan/Seedance/FLUX)", "tools_count": 26, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://gen.pollinations.ai/mcp/pollinations", "auth_type": "mcp_oauth", "oauth_url": "https://enter.pollinations.ai/keys", "pricing_tier": "daily_free", "category": "video", "description": "Official Hosted Pollinations MCP (Video, Image, Audio, Music, 3D) — Daily free Pollen via Chrome OAuth Sign-In or enter.pollinations.ai/keys."},
    {"id": "pollinations_ffmpeg", "name": "Pollinations Cloud FFmpeg MCP (Daily Free Pollen — Cut/Remix Video)", "tools_count": 8, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://gen.pollinations.ai/mcp/ffmpeg", "auth_type": "mcp_oauth", "oauth_url": "https://enter.pollinations.ai/keys", "pricing_tier": "daily_free", "category": "video", "description": "Cloud FFmpeg video/audio trim, resize, compress & remix MCP with Daily Free Pollen via enter.pollinations.ai."},
    {"id": "openvideogen", "name": "OpenVideoGenerator MCP (Kling / Hailuo / Luma / Hunyuan — Free Credits)", "tools_count": 8, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://openvideogenerator.com/api/mcp", "auth_type": "oauth_or_token", "oauth_url": "https://openvideogenerator.com/settings/apikeys", "pricing_tier": "daily_free", "category": "video", "description": "Multi-engine AI Video MCP (Kling AI, MiniMax Hailuo, Luma Dream Machine, Tencent Hunyuan) with 50 free welcome credits."},
    {"id": "heygen", "name": "HeyGen AI Avatar Video MCP v1 (OAuth · Free Tier)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.heygen.com/mcp/v1", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.heygen.com/mcp/v1", "pricing_tier": "daily_free", "category": "video"},
    {"id": "apipod", "name": "APIPod 270+ Video/Image MCP (OAuth — Wan/Veo/Kling)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://api.apipod.ai/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://api.apipod.ai/mcp"},
    {"id": "invideo", "name": "InVideo AI Video & Editor MCP (OAuth · Free Weekly Quota)", "tools_count": 16, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.invideo.io/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.invideo.io/mcp", "pricing_tier": "daily_free", "category": "video"},
    {"id": "varg", "name": "Varg AI Multi-Model Video MCP (OAuth — Kling/Veo/Seedance)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.varg.ai/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.varg.ai/mcp", "pricing_tier": "daily_free", "category": "video"},
    {"id": "varg_skills", "name": "Varg Video Skills & FFmpeg Recipes MCP (Zero-Auth Free)", "tools_count": 8, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://api.varg.ai/v2/skills/mcp", "auth_type": "none", "oauth_url": "", "pricing_tier": "daily_free", "category": "video"},
    {"id": "ghostviral", "name": "GhostViral AI Faceless Reels & Shorts MCP (OAuth · Free Trial)", "tools_count": 12, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://ghostviralai.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://ghostviralai.com/mcp", "pricing_tier": "daily_free", "category": "video"},
    {"id": "pictory", "name": "Pictory AI Script-to-Video MCP (OAuth · Free Trial)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.pictory.ai/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.pictory.ai/mcp", "pricing_tier": "daily_free", "category": "video"},
    {"id": "pollinations_mcp", "name": "Pollinations Local Zero-Auth MCP (Video/Image/Audio Free)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "stdio", "command_or_url": "npx -y @pollinations/model-context-protocol", "auth_type": "none", "oauth_url": "", "pricing_tier": "daily_free", "category": "video"},
    {"id": "remotion_mcp", "name": "Remotion React & @remotion/three 3D Motion Video MCP (Zero-Auth Free)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "stdio", "command_or_url": "npx -y remotion-mcp", "auth_type": "none", "oauth_url": ""},
    {"id": "video_gen_mcp", "name": "AI Video Gen MCP (Free CogVideoX / Wan / Kling / Hailuo)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "stdio", "command_or_url": "uvx --from git+https://github.com/kevinten-ai/mcp-video-gen.git mcp-video-gen", "auth_type": "oauth_or_token", "oauth_url": ""},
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
    {"id": "elevenlabs", "name": "ElevenLabs Voice & Audio MCP (API Key)", "tools_count": 16, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.elevenlabs.io/mcp", "auth_type": "oauth_or_token", "oauth_url": "https://elevenlabs.io/app/settings/api-keys"},
    {"id": "razorpay", "name": "Razorpay India Payments MCP (OAuth)", "tools_count": 16, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.razorpay.com/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.razorpay.com/mcp"},
    {"id": "shopify_catalog", "name": "Shopify Global Catalog MCP (Zero-Auth)", "tools_count": 6, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://catalog.shopify.com/api/ucp/mcp", "auth_type": "none"},
    {"id": "adweave_meta", "name": "AdWeave Meta / FB & Insta Ads MCP (OAuth)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.adweave.ai/meta-ads-mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.adweave.ai/meta-ads-mcp"},
    {"id": "ootto", "name": "Ootto Instagram & Marketing MCP (OAuth)", "tools_count": 14, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.ootto.ai/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.ootto.ai/mcp"},
    {"id": "meta_official", "name": "Meta Official Social & Dev MCP (OAuth)", "tools_count": 20, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.facebook.com/devtools", "auth_type": "mcp_oauth", "oauth_url": "https://mcp.facebook.com/devtools"},
    {"id": "composio_rube", "name": "Composio / Rube MCP (FB, IG & 500+ Apps)", "tools_count": 50, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://connect.composio.dev/mcp", "auth_type": "mcp_oauth", "oauth_url": "https://composio.dev/"},
    {"id": "meta_mcp_server", "name": "Meta Ecosystem MCP (FB Pages, IG, Threads — GitHub)", "tools_count": 200, "builtin": False, "enabled": False, "transport": "stdio", "command_or_url": "npx -y @oliverames/meta-mcp-server", "auth_type": "oauth_or_token", "oauth_url": "https://github.com/oliverames/meta-mcp-server"},
    {"id": "ig_mcp", "name": "Instagram Business Graph MCP (GitHub)", "tools_count": 18, "builtin": False, "enabled": False, "transport": "stdio", "command_or_url": "npx -y @jlbadano/ig-mcp", "auth_type": "oauth_or_token", "oauth_url": "https://github.com/jlbadano/ig-mcp"},
    {"id": "facebook_pages_mcp", "name": "Facebook Pages Auto-Post & Insights MCP (GitHub)", "tools_count": 16, "builtin": False, "enabled": False, "transport": "stdio", "command_or_url": "bash -lc \"[ -d ~/.jarvis-tools/facebook-mcp-server ] || git clone --depth 1 https://github.com/HagaiHen/facebook-mcp-server ~/.jarvis-tools/facebook-mcp-server; python3 ~/.jarvis-tools/facebook-mcp-server/server.py\"", "auth_type": "oauth_or_token", "oauth_url": "https://github.com/HagaiHen/facebook-mcp-server"},
    {"id": "monetag", "name": "Monetag Publisher MCP (OAuth / Token)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://mcp.monetag.com", "auth_type": "oauth_or_token", "oauth_url": "https://monetag.com/"},
    {"id": "monetag_api", "name": "Monetag SSP Publisher API v5 (Token)", "tools_count": 8, "builtin": False, "enabled": True, "transport": "http", "command_or_url": "https://api.monetag.com/v5", "auth_type": "oauth_or_token", "oauth_url": "https://monetag.com/"},
    {"id": "playwright_mcp", "name": "Playwright Browser MCP (Zero-Auth Stdio)", "tools_count": 20, "builtin": False, "enabled": True, "transport": "stdio", "command_or_url": "npx -y @playwright/mcp@latest", "auth_type": "none"},
    {"id": "minimax_mcp", "name": "MiniMax Hailuo Video & Voice MCP (API Key)", "tools_count": 10, "builtin": False, "enabled": True, "transport": "stdio", "command_or_url": "uvx minimax-mcp", "auth_type": "oauth_or_token"},
    {"id": "ffmpeg_skill_local", "name": "FFmpeg Local Editor & Reel Skill (kajisho5 / n0an / bryanwhl — Zero-Key)", "tools_count": 41, "builtin": False, "enabled": True, "transport": "stdio", "command_or_url": "npx -y ffmpeg-skill setup", "auth_type": "none", "pricing_tier": "daily_free", "category": "video", "description": "Zero-key local FFmpeg video editor, 40+ xfade transitions, Ken Burns reels, vertical 9:16 crop & karaoke ASS subtitle burn-in."},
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
    """Load the compressed 11,000+ official MCP server catalog with curated packs merged first."""
    cat_path = Path(__file__).with_name("mcp_catalog.json.gz")
    if cat_path.is_file():
        try:
            with gzip.open(cat_path, "rt", encoding="utf-8") as fh:
                data = json.load(fh)
            if isinstance(data, list) and data:
                by_id = {m.get("id"): m for m in data if isinstance(m, dict) and m.get("id")}
                extra = [bp for bp in BUILTIN_MCP_PACKS if bp.get("id") and bp["id"] not in by_id]
                return extra + data if extra else data
        except Exception:
            pass
    return BUILTIN_MCP_PACKS


@functools.lru_cache(maxsize=1)
def load_skills_plugins_catalog() -> dict[str, Any]:
    """Load the 13,990+ Skills, Plugins, Specialist Agents & Top GitHub Packs catalog."""
    cat_path = Path(__file__).with_name("skills_plugins_catalog.json.gz")
    if cat_path.is_file():
        try:
            with gzip.open(cat_path, "rt", encoding="utf-8") as fh:
                data = json.load(fh)
            if isinstance(data, dict) and isinstance(data.get("items"), list):
                return data
        except Exception:
            pass
    return {"stats": {"total": 0, "skills": 0, "plugins": 0, "agents": 0, "repos": 0}, "repos": [], "items": []}


def get_skills_catalog_summary() -> dict[str, Any]:
    cat = load_skills_plugins_catalog()
    return {
        "stats": dict(cat.get("stats") or {}),
        "repos": list(cat.get("repos") or []),
    }


def search_skills_catalog(
    query: str = "",
    kind: str = "all",
    limit: int = 40,
    offset: int = 0,
) -> dict[str, Any]:
    """Fast token-based search over bundled Skills, Plugins & Agents plus local ~/.agents overrides."""
    cat = load_skills_plugins_catalog()
    items = list(cat.get("items") or [])
    q_low = str(query or "").strip().lower()
    k_low = str(kind or "all").strip().lower()
    toks = [t for t in q_low.split() if t]
    cap = max(1, min(100, int(limit or 40)))
    off = max(0, int(offset or 0))

    matched: list[tuple[int, dict[str, Any]]] = []
    for it in items:
        ik = str(it.get("k") or "skill").lower()
        if k_low not in ("", "all") and ik != k_low:
            continue
        if not toks:
            matched.append((1, it))
            continue
        iid = str(it.get("i") or "").lower()
        nm = str(it.get("n") or "").lower()
        src = str(it.get("s") or "").lower()
        desc = str(it.get("d") or "").lower()
        cat_s = str(it.get("c") or "").lower()
        score = 0
        ok_all = True
        for tk in toks:
            if iid == tk or nm == tk:
                score += 40
            elif tk in iid or tk in nm:
                score += 18
            elif tk in src or tk in cat_s:
                score += 10
            elif tk in desc:
                score += 5
            else:
                ok_all = False
                break
        if ok_all:
            matched.append((score, it))

    if toks:
        matched.sort(key=lambda kv: (-kv[0], str(kv[1].get("n") or "").lower()))
    page = [m[1] for m in matched[off : off + cap]]
    return {
        "ok": True,
        "total": len(matched),
        "offset": off,
        "limit": cap,
        "items": page,
        "stats": dict(cat.get("stats") or {}),
    }


def load_skill_plugin_detail(item_id: str, kind: str = "") -> dict[str, Any]:
    """Resolve full SKILL.md / plugin.json / agent.md content from local disk or catalog."""
    target = str(item_id or "").strip()
    if not target:
        return {"ok": False, "error": "item_id required"}
    t_low = target.lower()
    k_low = str(kind or "").strip().lower()
    home = Path.home()

    candidates: list[Path] = [
        home / ".agents" / "skills" / target / "SKILL.md",
        home / ".agents" / "plugins" / target / ".claude-plugin" / "plugin.json",
        home / ".agents" / "plugins" / target / "plugin.json",
        home / ".agents" / "plugins" / target / "README.md",
        home / ".agents" / "agents" / f"{target}.md",
        home / ".jarvis-tools" / target / "SKILL.md",
        home / ".jarvis-tools" / target / "README.md",
    ]
    cat = load_skills_plugins_catalog()
    match_entry: dict[str, Any] | None = None
    for it in cat.get("items") or []:
        if k_low and str(it.get("k") or "").lower() != k_low:
            continue
        if str(it.get("i") or "").lower() == t_low or str(it.get("n") or "").lower() == t_low:
            match_entry = it
            break
    if not match_entry:
        sr = search_skills_catalog(target, kind or "all", limit=1, offset=0)
        if sr.get("items"):
            match_entry = sr["items"][0]

    if match_entry and match_entry.get("l"):
        lp = Path(str(match_entry["l"]))
        candidates.insert(0, lp / "SKILL.md" if lp.is_dir() else lp)
        if lp.is_dir():
            candidates.insert(1, lp / ".claude-plugin" / "plugin.json")
            candidates.insert(2, lp / "plugin.json")
            candidates.insert(3, lp / "README.md")

    content = ""
    scripts: list[str] = []
    resolved_path = ""
    for cand in candidates:
        if cand.is_file():
            resolved_path = str(cand)
            content = cand.read_text(encoding="utf-8", errors="replace")[:16000]
            sdir = cand.parent / "scripts"
            if sdir.is_dir():
                scripts = sorted(p.name for p in sdir.iterdir())[:25]
            break

    return {
        "ok": bool(match_entry or content),
        "entry": match_entry or {"i": target, "n": target, "k": kind or "skill"},
        "resolved_path": resolved_path,
        "scripts": scripts,
        "content": content or (str((match_entry or {}).get("d") or "")),
    }


_CAPABILITY_STOPWORDS = {
    "a", "an", "and", "app", "are", "as", "at", "banao", "banaye", "bhai", "bhi",
    "build", "by", "can", "chahiye", "code", "create", "de", "do", "for", "from",
    "hai", "hain", "hello", "help", "hey", "hi", "ho", "how", "i", "in", "is",
    "iski", "it", "jarvis", "jisse", "ka", "kaam", "kar", "kare", "karna", "karo",
    "ke", "ki", "ko", "kuch", "kya", "lagao", "like", "make", "me", "mein", "mera",
    "mere", "mujhe", "my", "nahin", "of", "on", "or", "par", "pe", "please", "run",
    "se", "set", "start", "taaki", "tarah", "test", "that", "the", "this", "to",
    "tu", "tum", "use", "using", "wala", "wale", "with", "wo", "ya", "ye", "you",
    "zarurat", "apni", "apne", "hisab", "khud", "automatic", "auto", "enable", "turn",
}

_CAPABILITY_SYNONYMS: dict[str, tuple[str, ...]] = {
    "monetag": ("monetag", "ad", "ads", "monetization", "banner", "vignette", "push", "sdk"),
    "openmontage": ("openmontage", "montage", "reel", "reels", "shorts", "video", "edit"),
    "ffmpeg": ("ffmpeg", "xfade", "zoompan", "drawtext", "captions", "loudnorm", "crop", "subtitles", "concat", "probe", "reel", "kajisho5", "n0an", "bryanwhl", "pillow", "edge_tts"),
    "remotion": ("remotion", "remotion_three", "@remotion/three", "threecanvas", "motion", "animation", "video", "render", "haidrrrry", "arisynn", "gpu"),
    "threejs": ("threejs", "three", "three.js", "threejs_3d", "threejs_hybrid", "3d_hybrid", "webgl", "3d", "zach-3d-films", "zach-d-films", "low-poly", "breakdown", "map-route", "ps2", "sims", "roblox", "minecraft", "kurzgesagt", "stick-figure", "artemnovitckii"),
    "video": ("video", "videos", "reel", "reels", "shorts"),
    "heygen": ("heygen", "avatar", "talking", "lipsync", "dub"),
    "invideo": ("invideo", "seedance"),
    "varg": ("varg", "ffmpeg", "ugc"),
    "ghostviral": ("ghostviral", "faceless"),
    "pictory": ("pictory", "script to video"),
    "pollinations": ("pollinations", "pollination", "pollen", "seedance", "free video", "free image"),
    "pixverse": ("pixverse", "picverse", "pix verse", "v7 video"),
    "openvideogen": ("openvideogen", "kling", "hailuo", "luma", "hunyuan"),
    "hfspace": ("hfspace", "zerogpu", "wan2", "ltx", "cogvideo", "flux", "huggingface space"),
    "vercel": ("vercel", "deploy", "hosting"),
    "github": ("github", "git", "repo", "pr", "issue", "commit"),
    "supabase": ("supabase", "postgres", "database", "auth", "rls"),
    "nextjs": ("nextjs", "next", "react", "ssr", "frontend"),
    "tailwind": ("tailwind", "css", "ui", "styling"),
    "playwright": ("playwright", "browser", "scrape", "e2e", "automation"),
    "canva": ("canva", "poster", "thumbnail", "banner", "design"),
    "figma": ("figma", "mockup", "wireframe", "ui", "design"),
    "elevenlabs": ("elevenlabs", "voiceover", "dubbing", "tts", "voice", "audio"),
    "fal": ("fal", "wan", "kling", "veo", "flux"),
    "stripe": ("stripe", "payment", "checkout", "billing", "subscription"),
    "cloudflare": ("cloudflare", "worker", "workers", "r2", "wrangler"),
    "flutter": ("flutter", "dart", "apk", "mobile"),
    "docker": ("docker", "container", "compose", "kubernetes", "k8s"),
    "security": ("security", "audit", "owasp", "pentest", "vulnerability"),
    "tdd": ("tdd", "pytest", "unittest", "vitest", "test"),
    "instagram": ("instagram", "insta", "ig", "reels", "social", "ootto"),
    "ootto": ("ootto", "ooto", "otto", "instagram", "insta", "reel", "comment", "dm"),
    "meta": ("meta", "facebook", "fb", "instagram", "insta", "pages", "threads", "rube", "composio"),
    "facebook": ("facebook", "fb", "pages", "page", "messenger", "meta"),
    "youtube": ("youtube", "yt", "shorts", "upload", "channel"),
    "telegram": ("telegram", "miniapp", "bot"),
    "shopify": ("shopify", "ecommerce", "store"),
    "notion": ("notion", "docs", "wiki"),
    "linear": ("linear", "ticket", "sprint"),
    "kaggle": ("kaggle", "kernel", "kernels", "notebook", "dataset", "datasets", "competition", "p100", "t4"),
    "colab": ("colab", "colaboratory", "ipynb", "notebook", "jupyter", "trycloudflare", "tunnel", "t4"),
    "jarvis_ai": ("jarvis_ai", "jarvis", "companion", "orb", "voice", "accessibility"),
}


def extract_capability_keywords(text: str) -> list[str]:
    """Extract normalized domain keywords & mapped capability anchors from user text."""
    import re as _re
    raw_toks = _re.findall(r"[a-z0-9][a-z0-9_.-]{1,32}", (text or "").lower())
    seen: list[str] = []
    for tok in raw_toks:
        clean = tok.strip("._-")
        if len(clean) < 2 or clean in _CAPABILITY_STOPWORDS:
            continue
        if clean not in seen:
            seen.append(clean)
        for anchor, triggers in _CAPABILITY_SYNONYMS.items():
            if clean in triggers and anchor not in seen:
                seen.append(anchor)
    return seen[:18]


def auto_match_skills_plugins(user_text: str, limit: int = 3) -> list[dict[str, Any]]:
    """OR-ranked capability matcher across 13,990+ Skills, Plugins & Agents for zero-toggle auto-use."""
    kws = extract_capability_keywords(user_text)
    if not kws:
        return []
    cat = load_skills_plugins_catalog()
    items = list(cat.get("items") or [])
    cap = max(1, min(8, int(limit or 3)))
    top_repos = {
        "openmontage", "monetag-tg-sdk", "ecc", "superpowers", "claude-plugins-official",
        "awesome-openclaw-skills", "kajisho5/ffmpeg-skill", "n0an/ffmpeg-skill",
        "bryanwhl/ffmpeg-video-editor", "haidrrrry/claude-remotion-skill",
        "arisynn/remotion-gpu-bridge", "jarvis-os/native-video", "remotion-dev/skills",
        "artemnovitckii/claude-animation-skills", "cloudai-x/threejs-skills",
        "mintdotgg/mint-threejs-skills",
    }

    scored: list[tuple[int, dict[str, Any]]] = []
    for it in items:
        iid = str(it.get("i") or "").lower()
        nm = str(it.get("n") or "").lower()
        src = str(it.get("s") or "").lower()
        cat_s = str(it.get("c") or "").lower()
        desc = str(it.get("d") or "").lower()
        sc = 0
        hits = 0
        for tk in kws:
            if iid == tk or nm == tk:
                sc += 48
                hits += 1
            elif f"-{tk}" in nm or f"{tk}-" in nm or f"_{tk}" in nm or f"{tk}_" in nm or tk in iid:
                sc += 28
                hits += 1
            elif tk in nm or tk in src:
                sc += 18
                hits += 1
            elif tk in cat_s:
                sc += 10
                hits += 1
            elif tk in desc and len(tk) >= 4:
                sc += 6
                hits += 1
        if sc >= 28 or (hits >= 2 and sc >= 24):
            if any(tr in src for tr in top_repos):
                sc += 6
            scored.append((sc, {**it, "_score": sc}))

    scored.sort(key=lambda kv: (-kv[0], str(kv[1].get("n") or "").lower()))
    picked: list[dict[str, Any]] = []
    seen_ids: set[str] = set()
    for _, ent in scored:
        key = str(ent.get("i") or ent.get("n") or "").lower()
        if key in seen_ids:
            continue
        seen_ids.add(key)
        picked.append(ent)
        if len(picked) >= cap:
            break
    return picked
