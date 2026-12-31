package com.israil.jarvisos;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Native SQLite Zero-Amnesia store for JarvisOS Android APK.
 * Mirrors jarvis_os_core SQLite schema cleanly on-device.
 */
public class JarvisDbHelper extends SQLiteOpenHelper {
    private static final String DB_NAME = "jarvis_os_android.db";
    private static final int DB_VERSION = 23;
    private static JSONArray cachedCatalog = null;
    private static int cachedTotalModels = 0;
    private static JSONArray cachedMcpCatalog = null;
    private static Map<String, JSONObject> cachedMcpMetaById = null;
    private static JSONObject cachedSkillsCatalog = null;
    private final Context appCtx;

    public JarvisDbHelper(Context ctx) {
        super(ctx, DB_NAME, null, DB_VERSION);
        this.appCtx = ctx.getApplicationContext();
        seedDefaults();
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS threads (" +
                "id TEXT PRIMARY KEY, title TEXT NOT NULL, project_name TEXT NOT NULL DEFAULT 'default'," +
                "backend_source TEXT NOT NULL DEFAULT 'jarvis_os', active_provider TEXT NOT NULL DEFAULT 'gemini'," +
                "active_model TEXT NOT NULL DEFAULT 'gemini-flash-lite-latest', created_at REAL NOT NULL, updated_at REAL NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS messages (" +
                "id TEXT PRIMARY KEY, thread_id TEXT NOT NULL, role TEXT NOT NULL, content TEXT NOT NULL," +
                "thought_text TEXT NOT NULL DEFAULT '', thought_ms INTEGER NOT NULL DEFAULT 0," +
                "tool_calls_json TEXT NOT NULL DEFAULT '[]', tool_results_json TEXT NOT NULL DEFAULT '[]'," +
                "edited_files_json TEXT NOT NULL DEFAULT '[]', steps_json TEXT NOT NULL DEFAULT '[]'," +
                "provider_id TEXT NOT NULL DEFAULT '', model_id TEXT NOT NULL DEFAULT ''," +
                "tokens_in INTEGER NOT NULL DEFAULT 0, tokens_out INTEGER NOT NULL DEFAULT 0, created_at REAL NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_msg_t ON messages(thread_id, created_at)");

        db.execSQL("CREATE TABLE IF NOT EXISTS task_checkpoints (" +
                "thread_id TEXT PRIMARY KEY, goal TEXT NOT NULL DEFAULT '', completed_steps_json TEXT NOT NULL DEFAULT '[]'," +
                "pending_step TEXT NOT NULL DEFAULT '', modified_files_json TEXT NOT NULL DEFAULT '[]'," +
                "rolling_digest TEXT NOT NULL DEFAULT '', updated_at REAL NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS file_checkpoints (" +
                "id TEXT PRIMARY KEY, thread_id TEXT NOT NULL, message_id TEXT NOT NULL, file_path TEXT NOT NULL," +
                "existed INTEGER NOT NULL, previous_content TEXT NOT NULL DEFAULT '', created_at REAL NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS memories (" +
                "id TEXT PRIMARY KEY, scope TEXT NOT NULL DEFAULT 'global', project_name TEXT NOT NULL DEFAULT ''," +
                "mode TEXT NOT NULL DEFAULT 'always', title TEXT NOT NULL, content TEXT NOT NULL, updated_at REAL NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS notes (" +
                "id TEXT PRIMARY KEY, kind TEXT NOT NULL DEFAULT 'note', title TEXT NOT NULL," +
                "body TEXT NOT NULL DEFAULT '', updated_at REAL NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS providers (" +
                "id TEXT PRIMARY KEY, config_json TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 1," +
                "is_custom INTEGER NOT NULL DEFAULT 0, priority INTEGER NOT NULL DEFAULT 50," +
                "models_json TEXT NOT NULL DEFAULT '[]', last_status TEXT NOT NULL DEFAULT 'unconfigured'," +
                "last_latency_ms INTEGER NOT NULL DEFAULT 0)");

        db.execSQL("CREATE TABLE IF NOT EXISTS secrets (" +
                "key TEXT PRIMARY KEY, value TEXT NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS settings (" +
                "key TEXT PRIMARY KEY, value TEXT NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS message_queue (" +
                "id TEXT PRIMARY KEY, thread_id TEXT NOT NULL, prompt TEXT NOT NULL," +
                "attachments_json TEXT NOT NULL DEFAULT '[]', position INTEGER NOT NULL DEFAULT 0," +
                "created_at REAL NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mq_t ON message_queue(thread_id, position, created_at)");

        db.execSQL("CREATE TABLE IF NOT EXISTS mcp_servers (" +
                "id TEXT PRIMARY KEY, name TEXT NOT NULL, transport TEXT NOT NULL DEFAULT 'builtin'," +
                "command_or_url TEXT NOT NULL DEFAULT '', auth_type TEXT NOT NULL DEFAULT 'none'," +
                "oauth_url TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1, tools_count INTEGER NOT NULL DEFAULT 0)");

        db.execSQL("CREATE TABLE IF NOT EXISTS saved_accounts (" +
                "id TEXT PRIMARY KEY, provider TEXT NOT NULL DEFAULT 'google', name TEXT NOT NULL DEFAULT ''," +
                "email TEXT NOT NULL DEFAULT '', plan_label TEXT NOT NULL DEFAULT 'Standard'," +
                "secret_ref TEXT NOT NULL DEFAULT '', is_active INTEGER NOT NULL DEFAULT 0, last_used_at REAL NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS skills (" +
                "id TEXT PRIMARY KEY, name TEXT NOT NULL, description TEXT NOT NULL DEFAULT ''," +
                "instructions TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1, updated_at REAL NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS slash_commands (" +
                "cmd TEXT PRIMARY KEY, title TEXT NOT NULL, prompt_template TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 1)");

        db.execSQL("CREATE TABLE IF NOT EXISTS social_queue (" +
                "id TEXT PRIMARY KEY, batch_id TEXT NOT NULL DEFAULT ''," +
                "scheduled_date TEXT NOT NULL, schedule_time TEXT NOT NULL DEFAULT '19:00'," +
                "platforms TEXT NOT NULL DEFAULT 'instagram,youtube'," +
                "title TEXT NOT NULL DEFAULT '', caption TEXT NOT NULL DEFAULT ''," +
                "topic TEXT NOT NULL DEFAULT '', source_ref TEXT NOT NULL DEFAULT ''," +
                "aspect INTEGER NOT NULL DEFAULT 0, duration_sec INTEGER NOT NULL DEFAULT 16," +
                "video_path TEXT NOT NULL DEFAULT '', video_uri TEXT NOT NULL DEFAULT ''," +
                "thumb_uri TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT 'PENDING'," +
                "ig_status TEXT NOT NULL DEFAULT '', yt_status TEXT NOT NULL DEFAULT ''," +
                "fb_status TEXT NOT NULL DEFAULT '', last_error TEXT NOT NULL DEFAULT ''," +
                "retry_count INTEGER NOT NULL DEFAULT 0," +
                "created_at REAL NOT NULL, updated_at REAL NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sq_date ON social_queue(scheduled_date, status)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            // Migrate legacy 8765 port (collides with AntiGem internal server) to dedicated JarvisOS Bridge port 18765
            db.execSQL("UPDATE settings SET value='http://127.0.0.1:18765' WHERE key='termux_bridge_url' AND value='http://127.0.0.1:8765'");
        }
        if (oldVersion < 3) {
            db.execSQL("CREATE TABLE IF NOT EXISTS social_queue (" +
                    "id TEXT PRIMARY KEY, batch_id TEXT NOT NULL DEFAULT ''," +
                    "scheduled_date TEXT NOT NULL, schedule_time TEXT NOT NULL DEFAULT '19:00'," +
                    "platforms TEXT NOT NULL DEFAULT 'instagram,youtube'," +
                    "title TEXT NOT NULL DEFAULT '', caption TEXT NOT NULL DEFAULT ''," +
                    "topic TEXT NOT NULL DEFAULT '', source_ref TEXT NOT NULL DEFAULT ''," +
                    "aspect INTEGER NOT NULL DEFAULT 0, duration_sec INTEGER NOT NULL DEFAULT 16," +
                    "video_path TEXT NOT NULL DEFAULT '', video_uri TEXT NOT NULL DEFAULT ''," +
                    "thumb_uri TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT 'PENDING'," +
                    "ig_status TEXT NOT NULL DEFAULT '', yt_status TEXT NOT NULL DEFAULT ''," +
                    "created_at REAL NOT NULL, updated_at REAL NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_sq_date ON social_queue(scheduled_date, status)");
        }
        if (oldVersion < 4) {
            db.execSQL("UPDATE settings SET value='113060634580-1ch6d82315gqed4ao6qvggq3rn9kg15b.apps.googleusercontent.com' " +
                    "WHERE key='google_oauth_client_id' AND (value='' OR value='749411115243-87qnnv7pmknvdblomjq06otbam91ui9s.apps.googleusercontent.com')");
        }
        if (oldVersion < 5) {
            db.execSQL("UPDATE settings SET value='749411115243-87qnnv7pmknvdblomjq06otbam91ui9s.apps.googleusercontent.com' " +
                    "WHERE key='google_oauth_client_id' AND value='113060634580-1ch6d82315gqed4ao6qvggq3rn9kg15b.apps.googleusercontent.com' " +
                    "AND COALESCE((SELECT value FROM settings WHERE key='google_oauth_client_secret'), '')=''");
        }
        if (oldVersion < 6) {
            seedMcpServers(db);
        }
        if (oldVersion < 7) {
            try {
                seedProvider(db, "pollinations", "Pollinations Free AI (Zero-Key)", "Pollinations", "#06B6D4", "openai", "none",
                        "https://text.pollinations.ai/openai",
                        "https://text.pollinations.ai/models",
                        "openai", 95,
                        new String[]{"openai", "openai-fast", "mistral"});
                setDefaultSetting(db, "tts_provider", "auto_neural");
                setDefaultSetting(db, "elevenlabs_voice_id", "K24eC7JpUgk8zMtQYrpV");
                setDefaultSetting(db, "jarvis_voice_name", "hi-IN-MadhurNeural");
                db.execSQL("UPDATE settings SET value='auto_neural' WHERE key='tts_provider' AND (value='' OR value='auto')");
                db.execSQL("UPDATE settings SET value='K24eC7JpUgk8zMtQYrpV' WHERE key='elevenlabs_voice_id' AND (value='' OR value='21m00Tcm4TlvDq8ikWAM')");
                db.execSQL("UPDATE settings SET value='hi-IN-MadhurNeural' WHERE key='jarvis_voice_name' AND (value='' OR value LIKE 'en-IN-Chirp3%')");
            } catch (Exception ignored) {}
        }
        if (oldVersion < 8) {
            try {
                seedMcpServers(db);
                db.execSQL("UPDATE settings SET value='Wan-AI/Wan2.1-T2V-1.3B' WHERE key='hf_video_model' AND (value='' OR value='ali-vilab/text-to-video-ms-1.7b')");
            } catch (Exception ignored) {}
        }
        if (oldVersion < 9) {
            try {
                seedMcpServers(db);
                seedProvider(db, "ollama", "Ollama / Local (4GB+ RAM)", "Ollama", "#64748B", "openai", "local",
                        "http://127.0.0.1:11434/v1",
                        "http://127.0.0.1:11434/api/tags",
                        "qwen2.5:3b", 13,
                        new String[]{"qwen2.5:3b", "qwen2.5-coder:3b", "qwen2.5:1.5b", "llama3.2:3b", "gemma2:2b", "qwen2.5-coder:7b"});
                db.execSQL("UPDATE providers SET default_model='qwen2.5:3b', models_json=? WHERE id='ollama'",
                        new Object[]{"[\"qwen2.5:3b\",\"qwen2.5-coder:3b\",\"qwen2.5:1.5b\",\"llama3.2:3b\",\"gemma2:2b\",\"qwen2.5-coder:7b\"]"});
            } catch (Exception ignored) {}
        }
        if (oldVersion < 10) {
            try {
                seedMcpServers(db);
            } catch (Exception ignored) {}
        }
        if (oldVersion < 11) {
            try {
                seedMcpServers(db);
            } catch (Exception ignored) {}
        }
        if (oldVersion < 12) {
            try {
                seedMcpServers(db);
            } catch (Exception ignored) {}
        }
        if (oldVersion < 16) {
            try {
                seedMcpServers(db);
                db.execSQL("DELETE FROM settings WHERE key='mcp_probed:huggingface'");
            } catch (Exception ignored) {}
        }
        if (oldVersion < 17) {
            try {
                cachedMcpCatalog = null;
                cachedMcpMetaById = null;
                seedMcpServers(db);
            } catch (Exception ignored) {}
        }
        if (oldVersion < 19) {
            try {
                cachedCatalog = null;
                db.execSQL("UPDATE providers SET models_json='[]' WHERE is_custom=0 AND (last_status='untested' OR last_status='') AND id IN ('gemini','google_oauth','openrouter','groq','anthropic','openai','deepseek','mistral')");
            } catch (Exception ignored) {}
        }
        if (oldVersion < 20) {
            try {
                cachedCatalog = null;
                String[][] fixes = {
                        {"gemini", "gemini-flash-lite-latest", "[\"gemini-flash-lite-latest\",\"gemini-3.5-flash-lite\",\"gemini-3.5-flash\",\"gemini-flash-latest\",\"gemini-3.1-pro-preview\"]"},
                        {"google_oauth", "gemini-flash-lite-latest", "[\"gemini-flash-lite-latest\",\"gemini-3.5-flash\",\"gemini-flash-latest\",\"gemini-3.1-pro-preview\"]"},
                        {"groq", "openai/gpt-oss-20b", "[\"openai/gpt-oss-20b\",\"openai/gpt-oss-120b\",\"qwen/qwen3.8-27b\",\"qwen/qwen3-32b\",\"llama-3.1-8b-instant\"]"},
                        {"openrouter", "openrouter/free", "[\"openrouter/free\",\"recursive/flint-v1.1:free\",\"liquid/lfm-3-1.7b:free\",\"nvidia/nemotron-3.5-lightning:free\",\"google/gemma-4-26b-a4b-it:free\"]"},
                        {"nvidia", "qwen/qwen4-35b-a3b", "[\"qwen/qwen4-35b-a3b\",\"nvidia/nemotron-3.5-lightning-30b-a3b\",\"nvidia/nemotron-3.5-super-vl-120b-a12b\",\"moonshotai/kimi-k3.1-pro\"]"}
                };
                for (String[] fx : fixes) {
                    try (android.database.Cursor c = db.rawQuery("SELECT config_json FROM providers WHERE id=?", new String[]{fx[0]})) {
                        if (c.moveToFirst()) {
                            String cfgStr = c.getString(0);
                            org.json.JSONObject cfg = new org.json.JSONObject(cfgStr != null ? cfgStr : "{}");
                            cfg.put("default_model", fx[1]);
                            org.json.JSONArray marr = new org.json.JSONArray();
                            org.json.JSONArray idsArr = new org.json.JSONArray(fx[2]);
                            for (int i = 0; i < idsArr.length(); i++) {
                                String mid = idsArr.getString(i);
                                marr.put(new org.json.JSONObject().put("id", mid).put("name", mid)
                                        .put("context", "groq".equals(fx[0]) ? 131072 : 1048576)
                                        .put("tools", true)
                                        .put("vision", !"groq".equals(fx[0]) || mid.contains("qwen3.8")));
                            }
                            android.content.ContentValues cv = new android.content.ContentValues();
                            cv.put("config_json", cfg.toString());
                            cv.put("models_json", marr.toString());
                            db.update("providers", cv, "id=?", new String[]{fx[0]});
                        }
                    } catch (Throwable ignored) {}
                }
                db.execSQL("UPDATE threads SET active_model='auto' WHERE active_model IN ('gemini-2.5-flash','gemini-2.5-pro','gemini-2.5-flash-lite','llama-3.3-70b-versatile','deepseek/deepseek-chat-v3-0324:free','gemini-2.5-flash-preview-tts','meta-llama/llama-prompt-guard-2-86m')");
                db.execSQL("UPDATE settings SET value='auto' WHERE key='active_model' AND value IN ('gemini-2.5-flash','gemini-2.5-pro','gemini-2.5-flash-lite','llama-3.3-70b-versatile','deepseek/deepseek-chat-v3-0324:free')");
            } catch (Exception ignored) {}
        }
        if (oldVersion < 21) {
            ensureSocialQueueColumns(db);
        }
        if (oldVersion < 23) {
            db.execSQL("INSERT OR REPLACE INTO settings(key, value) VALUES "
                    + "('command_permission_mode', 'auto_run'),"
                    + "('permission_mode', 'auto_run'),"
                    + "('banking_shield', '0'),"
                    + "('terminal_runner', 'auto')");
        }
    }

    private void ensureSocialQueueColumns(SQLiteDatabase db) {
        String[][] cols = {
                {"fb_status", "TEXT NOT NULL DEFAULT ''"},
                {"last_error", "TEXT NOT NULL DEFAULT ''"},
                {"retry_count", "INTEGER NOT NULL DEFAULT 0"}
        };
        for (String[] col : cols) {
            try {
                db.execSQL("ALTER TABLE social_queue ADD COLUMN " + col[0] + " " + col[1]);
            } catch (Exception ignored) {}
        }
    }

    private void seedDefaults() {
        SQLiteDatabase db = getWritableDatabase();
        db.execSQL("CREATE TABLE IF NOT EXISTS message_queue (" +
                "id TEXT PRIMARY KEY, thread_id TEXT NOT NULL, prompt TEXT NOT NULL," +
                "attachments_json TEXT NOT NULL DEFAULT '[]', position INTEGER NOT NULL DEFAULT 0," +
                "created_at REAL NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mq_t ON message_queue(thread_id, position, created_at)");
        db.execSQL("CREATE TABLE IF NOT EXISTS mcp_servers (" +
                "id TEXT PRIMARY KEY, name TEXT NOT NULL, transport TEXT NOT NULL DEFAULT 'builtin'," +
                "command_or_url TEXT NOT NULL DEFAULT '', auth_type TEXT NOT NULL DEFAULT 'none'," +
                "oauth_url TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1, tools_count INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE IF NOT EXISTS saved_accounts (" +
                "id TEXT PRIMARY KEY, provider TEXT NOT NULL DEFAULT 'google', name TEXT NOT NULL DEFAULT ''," +
                "email TEXT NOT NULL DEFAULT '', plan_label TEXT NOT NULL DEFAULT 'Standard'," +
                "secret_ref TEXT NOT NULL DEFAULT '', is_active INTEGER NOT NULL DEFAULT 0, last_used_at REAL NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS skills (" +
                "id TEXT PRIMARY KEY, name TEXT NOT NULL, description TEXT NOT NULL DEFAULT ''," +
                "instructions TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1, updated_at REAL NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS slash_commands (" +
                "cmd TEXT PRIMARY KEY, title TEXT NOT NULL, prompt_template TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 1)");
        db.execSQL("CREATE TABLE IF NOT EXISTS social_queue (" +
                "id TEXT PRIMARY KEY, batch_id TEXT NOT NULL DEFAULT ''," +
                "scheduled_date TEXT NOT NULL, schedule_time TEXT NOT NULL DEFAULT '19:00'," +
                "platforms TEXT NOT NULL DEFAULT 'instagram,youtube'," +
                "title TEXT NOT NULL DEFAULT '', caption TEXT NOT NULL DEFAULT ''," +
                "topic TEXT NOT NULL DEFAULT '', source_ref TEXT NOT NULL DEFAULT ''," +
                "aspect INTEGER NOT NULL DEFAULT 0, duration_sec INTEGER NOT NULL DEFAULT 16," +
                "video_path TEXT NOT NULL DEFAULT '', video_uri TEXT NOT NULL DEFAULT ''," +
                "thumb_uri TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT 'PENDING'," +
                "ig_status TEXT NOT NULL DEFAULT '', yt_status TEXT NOT NULL DEFAULT ''," +
                "fb_status TEXT NOT NULL DEFAULT '', last_error TEXT NOT NULL DEFAULT ''," +
                "retry_count INTEGER NOT NULL DEFAULT 0," +
                "created_at REAL NOT NULL, updated_at REAL NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sq_date ON social_queue(scheduled_date, status)");
        ensureSocialQueueColumns(db);
        seedMcpServers(db);
        seedSlashCommands(db);
        setDefaultSetting(db, "auto_queue_send", "1");
        try {
            seedProvider(db, "gemini", "Google Gemini (AI Studio)", "Gemini", "#4285F4", "gemini", "api_key_or_oauth",
                    "https://generativelanguage.googleapis.com/v1beta",
                    "https://generativelanguage.googleapis.com/v1beta/models",
                    "gemini-flash-lite-latest", 1,
                    new String[]{"gemini-flash-lite-latest", "gemini-3.5-flash-lite", "gemini-3.5-flash", "gemini-flash-latest", "gemini-3.1-pro-preview"});

            seedProvider(db, "google_oauth", "Google Account OAuth", "Google OAuth", "#0F9D58", "gemini_oauth", "oauth",
                    "https://generativelanguage.googleapis.com/v1beta",
                    "https://generativelanguage.googleapis.com/v1beta/models",
                    "gemini-flash-lite-latest", 2,
                    new String[]{"gemini-flash-lite-latest", "gemini-3.5-flash", "gemini-flash-latest", "gemini-3.1-pro-preview"});

            seedProvider(db, "groq", "Groq Cloud (Ultra-Fast)", "Groq", "#F55036", "openai", "api_key",
                    "https://api.groq.com/openai/v1",
                    "https://api.groq.com/openai/v1/models",
                    "openai/gpt-oss-20b", 3,
                    new String[]{"openai/gpt-oss-20b", "openai/gpt-oss-120b", "qwen/qwen3.8-27b", "qwen/qwen3-32b", "llama-3.1-8b-instant"});

            seedProvider(db, "openrouter", "OpenRouter (Free & Pro)", "OpenRouter", "#6366F1", "openai", "api_key",
                    "https://openrouter.ai/api/v1",
                    "https://openrouter.ai/api/v1/models",
                    "openrouter/free", 4,
                    new String[]{"openrouter/free", "recursive/flint-v1.1:free", "liquid/lfm-3-1.7b:free", "nvidia/nemotron-3.5-lightning:free", "google/gemma-4-26b-a4b-it:free"});

            seedProvider(db, "github_oauth", "GitHub Models / OAuth", "GitHub", "#24292F", "openai", "oauth",
                    "https://models.inference.ai.azure.com",
                    "https://models.inference.ai.azure.com/models",
                    "gpt-4o", 5,
                    new String[]{"gpt-4o", "gpt-4o-mini"});

            seedProvider(db, "anthropic", "Anthropic Claude", "Claude", "#D97757", "anthropic", "api_key",
                    "https://api.anthropic.com/v1",
                    "https://api.anthropic.com/v1/models",
                    "claude-sonnet-4-20250514", 6,
                    new String[]{"claude-sonnet-4-20250514", "claude-3-5-haiku-20241022"});

            seedProvider(db, "openai", "OpenAI", "OpenAI", "#10A37F", "openai", "api_key",
                    "https://api.openai.com/v1",
                    "https://api.openai.com/v1/models",
                    "gpt-4.1-mini", 7,
                    new String[]{"gpt-4.1", "gpt-4.1-mini"});

            seedProvider(db, "deepseek", "DeepSeek API", "DeepSeek", "#4D6BFE", "openai", "api_key",
                    "https://api.deepseek.com/v1",
                    "https://api.deepseek.com/v1/models",
                    "deepseek-chat", 8,
                    new String[]{"deepseek-chat", "deepseek-reasoner"});

            seedProvider(db, "mistral", "Mistral / Codestral", "Mistral", "#FF7000", "openai", "api_key",
                    "https://api.mistral.ai/v1",
                    "https://api.mistral.ai/v1/models",
                    "codestral-latest", 9,
                    new String[]{"codestral-latest", "mistral-small-latest"});

            seedProvider(db, "cerebras", "Cerebras Inference", "Cerebras", "#EC4899", "openai", "api_key",
                    "https://api.cerebras.ai/v1",
                    "https://api.cerebras.ai/v1/models",
                    "llama-3.3-70b", 10,
                    new String[]{"llama-3.3-70b"});

            seedProvider(db, "together", "Together AI", "Together", "#0EA5E9", "openai", "api_key",
                    "https://api.together.xyz/v1",
                    "https://api.together.xyz/v1/models",
                    "meta-llama/Llama-3.3-70B-Instruct-Turbo", 11,
                    new String[]{"meta-llama/Llama-3.3-70B-Instruct-Turbo"});

            seedProvider(db, "huggingface", "HuggingFace Router", "HuggingFace", "#FFD21E", "openai", "api_key",
                    "https://router.huggingface.co/v1",
                    "https://router.huggingface.co/v1/models",
                    "Qwen/Qwen2.5-Coder-32B-Instruct", 12,
                    new String[]{"Qwen/Qwen2.5-Coder-32B-Instruct"});

            seedProvider(db, "ollama", "Ollama / Local (4GB+ RAM)", "Ollama", "#64748B", "openai", "local",
                    "http://127.0.0.1:11434/v1",
                    "http://127.0.0.1:11434/api/tags",
                    "qwen2.5:3b", 13,
                    new String[]{"qwen2.5:3b", "qwen2.5-coder:3b", "qwen2.5:1.5b", "llama3.2:3b", "gemma2:2b", "qwen2.5-coder:7b"});

            seedProvider(db, "pollinations", "Pollinations Free AI (Zero-Key)", "Pollinations", "#06B6D4", "openai", "none",
                    "https://text.pollinations.ai/openai",
                    "https://text.pollinations.ai/models",
                    "openai", 95,
                    new String[]{"openai", "openai-fast", "mistral"});

            seedProvider(db, "xai", "xAI Grok", "xAI", "#111827", "openai", "api_key",
                    "https://api.x.ai/v1",
                    "https://api.x.ai/v1/models",
                    "grok-3-mini-fast", 14,
                    new String[]{"grok-3", "grok-3-mini-fast", "grok-2-vision-1212"});

            seedProvider(db, "nvidia", "NVIDIA NIM Build", "NVIDIA", "#76B900", "openai", "api_key",
                    "https://integrate.api.nvidia.com/v1",
                    "https://integrate.api.nvidia.com/v1/models",
                    "meta/llama-3.3-70b-instruct", 15,
                    new String[]{"meta/llama-3.3-70b-instruct", "deepseek-ai/deepseek-r1", "qwen/qwen2.5-coder-32b-instruct"});

            seedProvider(db, "perplexity", "Perplexity Sonar", "Perplexity", "#22D3EE", "openai", "api_key",
                    "https://api.perplexity.ai",
                    "https://api.perplexity.ai/models",
                    "sonar-pro", 16,
                    new String[]{"sonar", "sonar-pro", "sonar-reasoning-pro"});

            seedProvider(db, "cohere", "Cohere Command", "Cohere", "#39594D", "openai", "api_key",
                    "https://api.cohere.ai/compatibility/v1",
                    "https://api.cohere.ai/compatibility/v1/models",
                    "command-a-03-2025", 17,
                    new String[]{"command-a-03-2025", "command-r-plus"});

            seedProvider(db, "sambanova", "SambaNova Cloud", "SambaNova", "#F97316", "openai", "api_key",
                    "https://api.sambanova.ai/v1",
                    "https://api.sambanova.ai/v1/models",
                    "Meta-Llama-3.3-70B-Instruct", 18,
                    new String[]{"Meta-Llama-3.3-70B-Instruct", "DeepSeek-R1-Distill-Llama-70B"});

            seedProvider(db, "fireworks-ai", "Fireworks AI", "Fireworks", "#EF4444", "openai", "api_key",
                    "https://api.fireworks.ai/inference/v1",
                    "https://api.fireworks.ai/inference/v1/models",
                    "accounts/fireworks/models/llama-v3p3-70b-instruct", 19,
                    new String[]{"accounts/fireworks/models/llama-v3p3-70b-instruct"});

            seedProvider(db, "deepinfra", "DeepInfra", "DeepInfra", "#6366F1", "openai", "api_key",
                    "https://api.deepinfra.com/v1/openai",
                    "https://api.deepinfra.com/v1/openai/models",
                    "meta-llama/Llama-3.3-70B-Instruct", 20,
                    new String[]{"meta-llama/Llama-3.3-70B-Instruct", "Qwen/Qwen2.5-72B-Instruct"});

            seedProvider(db, "fal", "fal.ai Video & Flux Studio", "fal.ai", "#8B5CF6", "video", "api_key",
                    "https://queue.fal.run",
                    "",
                    "fal-ai/wan/v2.2-a14b/text-to-video", 21,
                    new String[]{"fal-ai/wan/v2.2-a14b/text-to-video", "fal-ai/flux/schnell"});

            seedProvider(db, "replicate", "Replicate Video & Image", "Replicate", "#EC4899", "video", "api_key",
                    "https://api.replicate.com/v1",
                    "",
                    "minimax/video-01", 22,
                    new String[]{"minimax/video-01", "wan-video/wan-2.1-t2v-480p"});

            seedProvider(db, "kie", "Kie.ai Veo3 / Kling / Sora2", "Kie.ai", "#0EA5E9", "video", "api_key",
                    "https://api.kie.ai/api/v1",
                    "",
                    "veo3_fast", 23,
                    new String[]{"veo3_fast", "veo3", "kling/v2-1-master"});

            seedProvider(db, "wireflow", "Wireflow AI Studio (2K-8K)", "Wireflow", "#06B6D4", "video", "api_key",
                    "https://api.wireflow.ai/v1",
                    "",
                    "wireflow-pro", 24,
                    new String[]{"wireflow-pro"});

            setDefaultSetting(db, "tts_provider", "auto_neural");
            setDefaultSetting(db, "elevenlabs_voice_id", "K24eC7JpUgk8zMtQYrpV");
            setDefaultSetting(db, "jarvis_voice_name", "hi-IN-MadhurNeural");

            setDefaultSetting(db, "theme_id", "starry_night");
            setDefaultSetting(db, "ai_reply_language", "english");
            setDefaultSetting(db, "token_diet_enabled", "1");
            setDefaultSetting(db, "auto_switch_enabled", "1");
            setDefaultSetting(db, "auto_capabilities", "1");
            setDefaultSetting(db, "active_provider", "auto");
            setDefaultSetting(db, "active_model", "auto");
            setDefaultSetting(db, "active_agent", "antigravity");
            setDefaultSetting(db, "thinking_level", "extra_high");
            setDefaultSetting(db, "command_permission_mode", "auto_run");
            setDefaultSetting(db, "terminal_runner", "auto");
            setDefaultSetting(db, "cloud_agents_enabled", "1");
            setDefaultSetting(db, "voice_calls_floating", "0");
            setDefaultSetting(db, "stem_diagrams_enabled", "1");
            setDefaultSetting(db, "jarvis_voice_enabled", "1");
            setDefaultSetting(db, "checkpoints_enabled", "1");
            setDefaultSetting(db, "background_mode", "smart_on_demand");
            setDefaultSetting(db, "termux_keep_wakelock", "0");
            setDefaultSetting(db, "google_oauth_client_id", "749411115243-87qnnv7pmknvdblomjq06otbam91ui9s.apps.googleusercontent.com");
            db.execSQL("UPDATE settings SET value='749411115243-87qnnv7pmknvdblomjq06otbam91ui9s.apps.googleusercontent.com' WHERE key='google_oauth_client_id' AND (value='' OR (value='113060634580-1ch6d82315gqed4ao6qvggq3rn9kg15b.apps.googleusercontent.com' AND COALESCE((SELECT value FROM settings WHERE key='google_oauth_client_secret'), '')=''))");
            setDefaultSetting(db, "github_oauth_client_id", "");
            setDefaultSetting(db, "dead_models", "{}");
            setDefaultSetting(db, "floating_overlay_enabled", "0");
            setDefaultSetting(db, "social_schedule_enabled", "0");
            setDefaultSetting(db, "social_schedule_time", "19:00");
            setDefaultSetting(db, "social_default_platforms", "instagram,youtube");
            setDefaultSetting(db, "last_social_run_date", "");
            setDefaultSetting(db, "active_pet", "{\"id\":\"mist\",\"name\":\"Mist\",\"color\":\"#e2e8f0\",\"aura\":\"#93c5fd\",\"hair\":\"mist\",\"enabled\":true}");
            setDefaultSetting(db, "termux_bridge_url", "http://127.0.0.1:18765");
            db.execSQL("UPDATE settings SET value='http://127.0.0.1:18765' WHERE key='termux_bridge_url' AND value='http://127.0.0.1:8765'");
            setDefaultSetting(db, "pc_bridge_url", "");
            setDefaultSetting(db, "permission_mode", "auto_run");
            setDefaultSetting(db, "banking_shield", "0");
            seedMemoryIfMissing(db, "Creator & Identity", "JarvisOS is created by Israil. Only mention Israil when asked who made or created Jarvis.", "global");
            seedMemoryIfMissing(db, "Execution & Tool Style", "Act autonomously and fast like a capable partner/bhai in the user's preferred language. Run real tools, web searches, browser actions, and terminal commands instead of claiming limits.", "global");
        } catch (JSONException ignored) {
        }
    }

    private void seedMemoryIfMissing(SQLiteDatabase db, String title, String content, String scope) {
        try (Cursor c = db.rawQuery("SELECT id FROM memories WHERE LOWER(title)=LOWER(?) AND scope=?", new String[]{title, scope})) {
            if (c.moveToFirst()) return;
        }
        ContentValues cv = new ContentValues();
        cv.put("id", UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        cv.put("scope", scope);
        cv.put("project_name", "");
        cv.put("mode", "always");
        cv.put("title", title);
        cv.put("content", content);
        cv.put("updated_at", System.currentTimeMillis() / 1000.0);
        db.insertWithOnConflict("memories", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    private void seedProvider(SQLiteDatabase db, String id, String name, String shortName, String color,
                              String protocol, String authType, String baseUrl, String modelsUrl,
                              String defModel, int priority, String[] fallback) throws JSONException {
        JSONArray models = new JSONArray();
        for (String m : fallback) {
            JSONObject mo = new JSONObject();
            mo.put("id", m);
            mo.put("name", m);
            mo.put("context", id.startsWith("gemini") || id.startsWith("google") ? 1048576 : 131072);
            mo.put("tools", true);
            models.put(mo);
        }
        JSONObject cfg = new JSONObject();
        cfg.put("id", id);
        cfg.put("name", name);
        cfg.put("short", shortName);
        cfg.put("color", color);
        cfg.put("protocol", protocol);
        cfg.put("auth_type", authType);
        cfg.put("base_url", baseUrl);
        cfg.put("models_url", modelsUrl);
        cfg.put("default_model", defModel);

        ContentValues cv = new ContentValues();
        cv.put("id", id);
        cv.put("config_json", cfg.toString());
        cv.put("enabled", 1);
        cv.put("is_custom", 0);
        cv.put("priority", priority);
        cv.put("models_json", models.toString());
        db.insertWithOnConflict("providers", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
    }

    private void setDefaultSetting(SQLiteDatabase db, String k, String v) {
        ContentValues cv = new ContentValues();
        cv.put("key", k);
        cv.put("value", v);
        db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
    }

    public String getSetting(String key, String def) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT value FROM settings WHERE key=?", new String[]{key})) {
            return c.moveToFirst() ? c.getString(0) : def;
        }
    }

    public void setSetting(String key, String value) {
        ContentValues cv = new ContentValues();
        cv.put("key", key);
        cv.put("value", value);
        getWritableDatabase().insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public JSONObject getAllSettingsJson() throws JSONException {
        JSONObject o = new JSONObject();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT key, value FROM settings", null)) {
            while (c.moveToNext()) o.put(c.getString(0), c.getString(1));
        }
        return o;
    }

    // --- Secrets & Multi-Key Vault ---
    public List<String> getProviderKeys(String providerId) {
        String raw = getSecret("prov_keys:" + providerId);
        List<String> out = new ArrayList<>();
        if (raw.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                String k = arr.optString(i, "").trim();
                if (!k.isEmpty()) out.add(k);
            }
        } catch (JSONException ignored) {}
        return out;
    }

    public void setProviderKeys(String providerId, List<String> keys) {
        JSONArray arr = new JSONArray();
        for (String k : keys) {
            if (k != null && !k.trim().isEmpty()) arr.put(k.trim());
        }
        setSecret("prov_keys:" + providerId, arr.toString());
    }

    public static List<String> parseMultiApiKeys(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        java.util.HashSet<String> labelWords = new java.util.HashSet<>(java.util.Arrays.asList(
                "key", "api", "apikey", "api_key", "token", "backup", "primary",
                "gemini", "groq", "openrouter", "nvidia", "huggingface", "kaggle",
                "openai", "anthropic", "claude", "mistral", "deepseek", "xai"
        ));
        StringBuilder cleaned = new StringBuilder();
        for (String line : raw.replace("\r", "\n").split("\n")) {
            // Strip numbered bullets even when attached without spaces (e.g. 1.gsk_... or 2)AIza...)
            String s = line.replaceAll("^\\s*(?:\\d{1,3}[.)\\]\\-:]|[-*•])\\s*", "")
                    .replaceAll("^(?:[a-zA-Z_]{2,18}(?:\\s*\\d+)?\\s*[:=]\\s*)", "")
                    .trim();
            if (!s.isEmpty()) {
                if (cleaned.length() > 0) cleaned.append(',');
                cleaned.append(s);
            }
        }
        String[] rawParts = cleaned.toString().split("[,;\\s]+");
        for (String part : rawParts) {
            String trimmed = part.replaceAll("^[\"']+|[\"']+$", "")
                    .replaceFirst("^\\d{1,3}[.)\\]:\\-](?=[A-Za-z_])", "")
                    .trim();
            if (trimmed.isEmpty() || trimmed.endsWith(":")) continue;
            String low = trimmed.toLowerCase(Locale.US).replaceAll("[:=]+$", "");
            if (labelWords.contains(low) || low.matches("^(?:key|api|token|backup)\\d*$")) continue;
            trimmed = trimmed.replaceFirst("^(?:[a-zA-Z_]{2,16}\\d*[:=])(?=[A-Za-z0-9_\\-])", "");
            if (rawParts.length > 1 && trimmed.length() < 10) continue;
            if (trimmed.length() >= 4 && !out.contains(trimmed)) out.add(trimmed);
        }
        return out;
    }

    public Set<String> getDeletedProviderIds() {
        Set<String> out = new HashSet<>();
        try {
            JSONArray arr = new JSONArray(getSetting("deleted_providers_json", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "").trim();
                if (!s.isEmpty()) out.add(s);
            }
        } catch (Exception ignored) {}
        return out;
    }

    private void setProviderDeletedFlag(String providerId, boolean deleted) {
        if (providerId == null || providerId.trim().isEmpty()) return;
        String pid = providerId.trim();
        try {
            Set<String> cur = getDeletedProviderIds();
            if (deleted) cur.add(pid);
            else cur.remove(pid);
            JSONArray arr = new JSONArray();
            for (String s : cur) arr.put(s);
            setSetting("deleted_providers_json", arr.toString());
        } catch (Exception ignored) {}
    }

    public void addProviderKey(String providerId, String key) {
        setProviderDeletedFlag(providerId, false);
        ensureCatalogProviderInDb(providerId);
        try {
            ContentValues cv = new ContentValues();
            cv.put("enabled", 1);
            getWritableDatabase().update("providers", cv, "id=?", new String[]{providerId});
        } catch (Exception ignored) {}
        List<String> list = getProviderKeys(providerId);
        for (String trimmed : parseMultiApiKeys(key)) {
            if (!list.contains(trimmed)) list.add(trimmed);
        }
        setProviderKeys(providerId, list);
    }

    public JSONArray removeProviderKey(String providerId, int index) {
        List<String> list = getProviderKeys(providerId);
        if (index >= 0 && index < list.size()) {
            list.remove(index);
            setProviderKeys(providerId, list);
        }
        JSONArray masked = new JSONArray();
        for (String k : list) {
            masked.put(k.length() > 10 ? (k.substring(0, 6) + "..." + k.substring(k.length() - 4)) : "****");
        }
        return masked;
    }

    public String getSecret(String key) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT value FROM secrets WHERE key=?", new String[]{key})) {
            return c.moveToFirst() ? c.getString(0) : "";
        }
    }

    public void setSecret(String key, String value) {
        ContentValues cv = new ContentValues();
        cv.put("key", key);
        cv.put("value", value);
        getWritableDatabase().insertWithOnConflict("secrets", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    // --- Threads & Messages ---
    public JSONObject createThread(String title, String project, String backend, String provider, String model) throws JSONException {
        String tid = UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        double now = System.currentTimeMillis() / 1000.0;
        String prov = (provider == null || provider.isEmpty()) ? getSetting("active_provider", "auto") : provider;
        String mod = (model == null || model.isEmpty()) ? getSetting("active_model", "auto") : model;
        ContentValues cv = new ContentValues();
        cv.put("id", tid);
        cv.put("title", (title == null || title.isEmpty()) ? "New Chat" : title);
        cv.put("project_name", (project == null || project.isEmpty()) ? "default" : project);
        cv.put("backend_source", (backend == null || backend.isEmpty()) ? "jarvis_os" : backend);
        cv.put("active_provider", prov);
        cv.put("active_model", mod);
        cv.put("created_at", now);
        cv.put("updated_at", now);
        getWritableDatabase().insert("threads", null, cv);

        ContentValues cp = new ContentValues();
        cp.put("thread_id", tid);
        cp.put("updated_at", now);
        getWritableDatabase().insertWithOnConflict("task_checkpoints", null, cp, SQLiteDatabase.CONFLICT_IGNORE);
        return getThread(tid);
    }

    public JSONObject getThread(String tid) throws JSONException {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM threads WHERE id=?", new String[]{tid})) {
            if (!c.moveToFirst()) return null;
            return cursorRowToJson(c);
        }
    }

    public JSONArray listThreads(String query) throws JSONException {
        JSONArray arr = new JSONArray();
        String sql = "SELECT * FROM threads ";
        String[] args = null;
        if (query != null && !query.trim().isEmpty()) {
            sql += "WHERE title LIKE ? OR project_name LIKE ? OR active_provider LIKE ? ";
            String q = "%" + query.trim() + "%";
            args = new String[]{q, q, q};
        }
        sql += "ORDER BY updated_at DESC LIMIT 200";
        try (Cursor c = getReadableDatabase().rawQuery(sql, args)) {
            while (c.moveToNext()) arr.put(cursorRowToJson(c));
        }
        return arr;
    }

    public void switchThreadModel(String tid, String provider, String model) {
        double now = System.currentTimeMillis() / 1000.0;
        SQLiteDatabase wdb = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("active_provider", provider);
        cv.put("active_model", model);
        cv.put("updated_at", now);
        wdb.update("threads", cv, "id=?", new String[]{tid});
        setSetting("active_provider", provider);
        setSetting("active_model", model);
        try {
            JSONObject cp = getTaskCheckpoint(tid);
            String goal = cp.optString("goal", "");
            if (goal.isEmpty()) {
                try (Cursor mc = wdb.rawQuery("SELECT content FROM messages WHERE thread_id=? AND role='user' ORDER BY created_at ASC LIMIT 1", new String[]{tid})) {
                    if (mc.moveToFirst()) goal = mc.getString(0);
                }
            }
            if (goal.length() > 360) goal = goal.substring(0, 360);
            ContentValues ccv = new ContentValues();
            ccv.put("thread_id", tid);
            ccv.put("goal", goal);
            ccv.put("completed_steps_json", cp.optString("completed_steps_json", "[]"));
            ccv.put("modified_files_json", cp.optString("modified_files_json", "[]"));
            ccv.put("rolling_digest", cp.optString("rolling_digest", ""));
            ccv.put("pending_step", "Provider/model switched to " + provider + "/" + model + " - stay strictly on active goal");
            ccv.put("updated_at", now);
            wdb.insertWithOnConflict("task_checkpoints", null, ccv, SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Exception ignored) {}
    }

    public JSONObject addMessage(String tid, String role, String content, String thought, long thoughtMs,
                                 JSONArray toolCalls, JSONArray toolResults, JSONArray editedFiles, JSONArray steps,
                                 String providerId, String modelId, String forcedId) throws JSONException {
        return addMessageWithUsage(tid, role, content, thought, thoughtMs, toolCalls, toolResults, editedFiles, steps, providerId, modelId, forcedId, 0, 0);
    }

    public JSONObject addMessageWithUsage(String tid, String role, String content, String thought, long thoughtMs,
                                          JSONArray toolCalls, JSONArray toolResults, JSONArray editedFiles, JSONArray steps,
                                          String providerId, String modelId, String forcedId, int tokensIn, int tokensOut) throws JSONException {
        String mid = (forcedId == null || forcedId.isEmpty())
                ? UUID.randomUUID().toString().replace("-", "").substring(0, 14) : forcedId;
        double now = System.currentTimeMillis() / 1000.0;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("id", mid);
        cv.put("thread_id", tid);
        cv.put("role", role);
        cv.put("content", content == null ? "" : content);
        cv.put("thought_text", thought == null ? "" : thought);
        cv.put("thought_ms", thoughtMs);
        cv.put("tool_calls_json", toolCalls == null ? "[]" : toolCalls.toString());
        cv.put("tool_results_json", toolResults == null ? "[]" : toolResults.toString());
        cv.put("edited_files_json", editedFiles == null ? "[]" : editedFiles.toString());
        cv.put("steps_json", steps == null ? "[]" : steps.toString());
        cv.put("provider_id", providerId == null ? "" : providerId);
        cv.put("model_id", modelId == null ? "" : modelId);
        cv.put("tokens_in", tokensIn);
        cv.put("tokens_out", tokensOut);
        cv.put("created_at", now);
        db.insert("messages", null, cv);

        ContentValues tv = new ContentValues();
        tv.put("updated_at", now);
        if ("user".equals(role) && content != null && !content.trim().isEmpty()) {
            JSONObject th = getThread(tid);
            if (th != null && "New Chat".equals(th.optString("title"))) {
                String line = content.trim().split("\\r?\\n")[0];
                tv.put("title", line.length() > 48 ? line.substring(0, 48) : line);
            }
        }
        db.update("threads", tv, "id=?", new String[]{tid});
        return cursorJsonFromValues(mid, tid, role, content, thought, thoughtMs, toolCalls, toolResults, editedFiles, steps, providerId, modelId, now, tokensIn, tokensOut);
    }

    public JSONObject exportThreadPackage(String tid) throws JSONException {
        JSONObject th = getThread(tid);
        if (th == null) return new JSONObject().put("ok", false);
        JSONArray msgs = getMessages(tid);
        return new JSONObject()
                .put("ok", true)
                .put("format", "jarvis_chat_v1")
                .put("thread", th)
                .put("messages", msgs);
    }

    public JSONObject upsertImportedThreadAndMessages(JSONObject exp) throws JSONException {
        if (exp == null || !exp.optBoolean("ok", false)) return new JSONObject().put("ok", false);
        JSONObject th = exp.optJSONObject("thread");
        JSONArray msgs = exp.optJSONArray("messages");
        if (th == null || msgs == null) return new JSONObject().put("ok", false);
        String tid = th.getString("id");
        double createdAt = th.optDouble("created_at", System.currentTimeMillis() / 1000.0);
        double updatedAt = th.optDouble("updated_at", createdAt);
        SQLiteDatabase wdb = getWritableDatabase();
        wdb.beginTransaction();
        try {
            ContentValues tcv = new ContentValues();
            tcv.put("id", tid);
            tcv.put("title", th.optString("title", "Imported Chat"));
            tcv.put("project_name", th.optString("project_name", "jarvis-core"));
            tcv.put("backend_source", th.optString("backend_source", "antigravity"));
            tcv.put("active_provider", th.optString("active_provider", "antigravity"));
            tcv.put("active_model", th.optString("active_model", "gemini-4-hydrogen-xhigh"));
            tcv.put("created_at", createdAt);
            tcv.put("updated_at", updatedAt);
            wdb.insertWithOnConflict("threads", null, tcv, SQLiteDatabase.CONFLICT_REPLACE);

            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.getJSONObject(i);
                ContentValues mcv = new ContentValues();
                mcv.put("id", m.getString("id"));
                mcv.put("thread_id", tid);
                mcv.put("role", m.optString("role", "user"));
                mcv.put("content", m.optString("content", ""));
                mcv.put("thought_text", m.optString("thought_text", ""));
                mcv.put("thought_ms", m.optLong("thought_ms", 0));
                mcv.put("tool_calls_json", "[]");
                mcv.put("tool_results_json", "[]");
                mcv.put("edited_files_json", "[]");
                mcv.put("steps_json", "[]");
                mcv.put("provider_id", m.optString("provider_id", ""));
                mcv.put("model_id", m.optString("model_id", ""));
                mcv.put("tokens_in", m.optInt("tokens_in", 0));
                mcv.put("tokens_out", m.optInt("tokens_out", 0));
                mcv.put("created_at", m.optDouble("created_at", updatedAt));
                wdb.insertWithOnConflict("messages", null, mcv, SQLiteDatabase.CONFLICT_REPLACE);
            }
            wdb.setTransactionSuccessful();
        } finally {
            wdb.endTransaction();
        }
        return new JSONObject().put("ok", true).put("thread_id", tid).put("title", th.optString("title"))
                .put("imported_count", msgs.length());
    }

    public JSONObject forkThread(String srcTid, String titleSuffix) throws JSONException {
        JSONObject src = getThread(srcTid);
        if (src == null) return createThread("Forked Chat", "default", "jarvis_os", "", "");
        JSONObject forked = createThread(
                src.optString("title", "Chat") + (titleSuffix == null ? " (Fork)" : titleSuffix),
                src.optString("project_name", "default"),
                src.optString("backend_source", "jarvis_os"),
                src.optString("active_provider", "gemini"),
                src.optString("active_model", "gemini-flash-lite-latest")
        );
        String newTid = forked.getString("id");
        JSONArray msgs = getMessages(srcTid);
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.getJSONObject(i);
            addMessageWithUsage(
                    newTid,
                    m.optString("role", "user"),
                    m.optString("content", ""),
                    m.optString("thought_text", ""),
                    m.optLong("thought_ms", 0),
                    m.optJSONArray("tool_calls"),
                    m.optJSONArray("tool_results"),
                    m.optJSONArray("edited_files"),
                    m.optJSONArray("steps"),
                    m.optString("provider_id", ""),
                    m.optString("model_id", ""),
                    null,
                    m.optInt("tokens_in", 0),
                    m.optInt("tokens_out", 0)
            );
        }
        return getThread(newTid);
    }

    public String getLastUserPrompt(String tid) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT content FROM messages WHERE thread_id=? AND role='user' ORDER BY created_at DESC LIMIT 1",
                new String[]{tid})) {
            return c.moveToFirst() ? c.getString(0) : "";
        }
    }

    public JSONArray getMessages(String tid) throws JSONException {
        JSONArray arr = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM messages WHERE thread_id=? ORDER BY created_at ASC", new String[]{tid})) {
            while (c.moveToNext()) {
                JSONObject o = cursorRowToJson(c);
                o.put("tool_calls", new JSONArray(o.optString("tool_calls_json", "[]")));
                o.put("tool_results", new JSONArray(o.optString("tool_results_json", "[]")));
                o.put("edited_files", new JSONArray(o.optString("edited_files_json", "[]")));
                o.put("steps", new JSONArray(o.optString("steps_json", "[]")));
                arr.put(o);
            }
        }
        return arr;
    }

    public void saveTaskCheckpoint(String tid, String goal, String pending, String digest, List<String> completed, List<String> files) {
        String finalGoal = goal == null ? "" : goal.trim();
        try {
            JSONObject cur = getTaskCheckpoint(tid);
            String prevGoal = cur.optString("goal", "").trim();
            if (!prevGoal.isEmpty() && (finalGoal.isEmpty() || (finalGoal.length() <= 32 && prevGoal.length() > 28 && !prevGoal.contains(finalGoal)))) {
                finalGoal = prevGoal.length() > 260 ? prevGoal : (prevGoal + " | Follow-up: " + finalGoal);
            }
        } catch (Exception ignored) {}
        if (finalGoal.length() > 360) finalGoal = finalGoal.substring(0, 360);
        ContentValues cv = new ContentValues();
        cv.put("thread_id", tid);
        cv.put("goal", finalGoal);
        cv.put("pending_step", pending == null ? "" : pending);
        cv.put("rolling_digest", digest == null ? "" : digest);
        cv.put("completed_steps_json", new JSONArray(completed).toString());
        cv.put("modified_files_json", new JSONArray(files).toString());
        cv.put("updated_at", System.currentTimeMillis() / 1000.0);
        getWritableDatabase().insertWithOnConflict("task_checkpoints", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public JSONObject getTaskCheckpoint(String tid) throws JSONException {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM task_checkpoints WHERE thread_id=?", new String[]{tid})) {
            if (c.moveToFirst()) return cursorRowToJson(c);
        }
        return new JSONObject();
    }

    public void recordFileCheckpoint(String tid, String messageId, File target) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id FROM file_checkpoints WHERE thread_id=? AND message_id=? AND file_path=?",
                new String[]{tid, messageId, target.getAbsolutePath()})) {
            if (c.moveToFirst()) return;
        }
        int existed = target.exists() ? 1 : 0;
        String prev = "";
        if (existed == 1 && target.isFile()) {
            try (FileInputStream fis = new FileInputStream(target)) {
                byte[] buf = new byte[(int) Math.min(target.length(), 512_000)];
                int read = fis.read(buf);
                if (read > 0) prev = new String(buf, 0, read, StandardCharsets.UTF_8);
            } catch (Exception ignored) {}
        }
        ContentValues cv = new ContentValues();
        cv.put("id", UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        cv.put("thread_id", tid);
        cv.put("message_id", messageId);
        cv.put("file_path", target.getAbsolutePath());
        cv.put("existed", existed);
        cv.put("previous_content", prev);
        cv.put("created_at", System.currentTimeMillis() / 1000.0);
        getWritableDatabase().insert("file_checkpoints", null, cv);
    }

    public JSONArray restoreFileCheckpoint(String tid, String messageId) {
        JSONArray restored = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT file_path, existed, previous_content FROM file_checkpoints WHERE thread_id=? AND message_id=?",
                new String[]{tid, messageId})) {
            while (c.moveToNext()) {
                File f = new File(c.getString(0));
                int existed = c.getInt(1);
                String prev = c.getString(2);
                try {
                    if (existed == 1) {
                        if (f.getParentFile() != null) f.getParentFile().mkdirs();
                        try (FileOutputStream fos = new FileOutputStream(f)) {
                            fos.write(prev.getBytes(StandardCharsets.UTF_8));
                        }
                    } else if (f.exists()) {
                        f.delete();
                    }
                    restored.put(f.getAbsolutePath());
                } catch (Exception ignored) {}
            }
        }
        return restored;
    }

    public JSONArray listAgents() throws JSONException {
        JSONArray arr = new JSONArray();
        boolean hasAnyKey = !getSecret("oauth_token:google_oauth").isEmpty() || !getProviderKeys("gemini").isEmpty()
                || !getProviderKeys("groq").isEmpty() || !getProviderKeys("openrouter").isEmpty();
        // id, name, tagline, color, provider_hint, auth_type, badge, kind, cli
        String[][] specs = {
                {"antigravity", "Antigravity (agy)", "Google OAuth • Own Hydrogen/Helium models + live 5h/7d limits", "#6366F1", "antigravity", "google_oauth_or_cli", "Google OAuth", "native_oauth", "agy"},
                {"aider", "Aider Coding Engine", "Open-Source • BYOK API Brain + Repo-Map/Diff/Shell (or aider CLI)", "#10B981", "openrouter", "api_key", "Open-Source", "open_source", "aider"},
                {"opencode", "OpenCode Harness", "Open-Source • Multi-provider BYOK loop + Termux opencode CLI", "#22D3EE", "groq", "api_key", "Open-Source", "open_source", "opencode"},
                {"claude_code", "Claude Code", "Open-Source/CLI • Anthropic BYOK API or Termux claude CLI", "#D97757", "anthropic", "api_key_or_cli", "Open-Source", "open_source", "claude"},
                {"codex", "Codex Harness", "Open-Source • OpenAI BYOK API or Termux codex CLI", "#10A37F", "openai", "api_key_or_cli", "Open-Source", "open_source", "codex"},
                {"gemini_cli", "Gemini CLI", "Open-Source • Google/Gemini BYOK API or Termux gemini CLI", "#4285F4", "google_oauth", "google_oauth_or_cli", "Open-Source", "open_source", "gemini"}
        };
        for (String[] sp : specs) {
            boolean connected = !getSecret("oauth_token:" + sp[0]).isEmpty()
                    || !getSecret("oauth_token:" + sp[4]).isEmpty()
                    || !getProviderKeys(sp[4]).isEmpty()
                    || (!"antigravity".equals(sp[0]) && hasAnyKey);
            arr.put(new JSONObject()
                    .put("id", sp[0])
                    .put("name", sp[1])
                    .put("subtitle", sp[2])
                    .put("tagline", sp[2])
                    .put("color", sp[3])
                    .put("provider_hint", sp[4])
                    .put("auth_type", sp[5])
                    .put("badge", sp[6])
                    .put("kind", sp[7])
                    .put("cli", sp[8])
                    .put("supports_oauth", "google_oauth_or_cli".equals(sp[5]))
                    .put("connected", connected));
        }
        return arr;
    }

    private synchronized JSONArray loadCatalogFromAssets() {
        if (cachedCatalog != null) return cachedCatalog;
        JSONArray loaded = new JSONArray();
        int modSum = 0;
        try (GZIPInputStream gzis = new GZIPInputStream(appCtx.getAssets().open("providers_catalog.json.gz"));
             BufferedReader br = new BufferedReader(new InputStreamReader(gzis, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String ln;
            while ((ln = br.readLine()) != null) sb.append(ln);
            loaded = new JSONArray(sb.toString());
            for (int i = 0; i < loaded.length(); i++) {
                JSONArray ms = loaded.getJSONObject(i).optJSONArray("models");
                if (ms != null) modSum += ms.length();
            }
        } catch (Exception ignored) {}
        cachedCatalog = loaded;
        cachedTotalModels = modSum;
        return cachedCatalog;
    }

    public JSONObject getCatalogStatsJson() throws JSONException {
        if (cachedCatalog == null) {
            return new JSONObject().put("providers", 350).put("models", 10374);
        }
        JSONArray cat = loadCatalogFromAssets();
        JSONArray dbOnly = listDbProvidersOnly();
        int pCount = Math.max(cat.length(), dbOnly.length());
        int mCount = Math.max(cachedTotalModels, 0);
        return new JSONObject().put("providers", pCount).put("models", mCount);
    }

    public void ensureCatalogProviderInDb(String pid) {
        if (pid == null || pid.isEmpty()) return;
        try {
            try (Cursor c = getReadableDatabase().rawQuery("SELECT id FROM providers WHERE id=?", new String[]{pid})) {
                if (c.moveToFirst()) return;
            }
            JSONArray cat = loadCatalogFromAssets();
            for (int i = 0; i < cat.length(); i++) {
                JSONObject p = cat.getJSONObject(i);
                if (pid.equals(p.optString("id"))) {
                    JSONArray ms = p.optJSONArray("models");
                    if (ms == null) ms = new JSONArray();
                    JSONObject cfg = new JSONObject(p.toString());
                    cfg.remove("models");
                    ContentValues cv = new ContentValues();
                    cv.put("id", pid);
                    cv.put("config_json", cfg.toString());
                    cv.put("enabled", 1);
                    cv.put("is_custom", 0);
                    cv.put("priority", p.optInt("priority", 50));
                    cv.put("models_json", ms.toString());
                    getWritableDatabase().insertWithOnConflict("providers", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
                    return;
                }
            }
        } catch (Exception ignored) {}
    }

    private JSONArray listDbProvidersOnly() throws JSONException {
        JSONArray arr = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM providers ORDER BY priority ASC, id ASC", null)) {
            while (c.moveToNext()) {
                JSONObject cfg = new JSONObject(c.getString(c.getColumnIndexOrThrow("config_json")));
                String pid = cfg.getString("id");
                cfg.put("enabled", c.getInt(c.getColumnIndexOrThrow("enabled")) == 1);
                cfg.put("is_custom", c.getInt(c.getColumnIndexOrThrow("is_custom")) == 1);
                cfg.put("priority", c.getInt(c.getColumnIndexOrThrow("priority")));
                JSONArray mods = new JSONArray(c.getString(c.getColumnIndexOrThrow("models_json")));
                cfg.put("models", mods);
                cfg.put("models_count", mods.length());
                String lastSt = c.getString(c.getColumnIndexOrThrow("last_status"));
                cfg.put("last_status", lastSt);
                cfg.put("last_latency_ms", c.getInt(c.getColumnIndexOrThrow("last_latency_ms")));
                List<String> keys = getProviderKeys(pid);
                String oauthTok = getSecret("oauth_token:" + pid);
                JSONArray masked = new JSONArray();
                for (String k : keys) {
                    masked.put(k.length() > 10 ? (k.substring(0, 6) + "..." + k.substring(k.length() - 4)) : "****");
                }
                cfg.put("keys_count", keys.size());
                cfg.put("keys_masked", masked);
                cfg.put("oauth_connected", !oauthTok.isEmpty());
                boolean isLocal = "local".equals(cfg.optString("auth_type"));
                boolean isNoAuth = "none".equals(cfg.optString("auth_type"));
                boolean googleScopeOk = !"google_oauth".equals(pid) || !keys.isEmpty() || hasGoogleLlmScope();
                boolean llmConn = !keys.isEmpty() || (googleScopeOk && !oauthTok.isEmpty()) || isNoAuth || (isLocal && "connected".equals(lastSt));
                cfg.put("connected", llmConn);
                cfg.put("llm_usable", llmConn);
                attachQuarantineInfo(cfg, pid, keys, oauthTok, googleScopeOk);
                arr.put(cfg);
            }
        }
        return arr;
    }

    public JSONArray listProviders() throws JSONException {
        Set<String> deletedIds = getDeletedProviderIds();
        JSONArray dbArr = listDbProvidersOnly();
        JSONArray cat = loadCatalogFromAssets();
        Map<String, JSONObject> byId = new LinkedHashMap<>();
        for (int i = 0; i < dbArr.length(); i++) {
            JSONObject p = dbArr.getJSONObject(i);
            String pid = p.optString("id");
            if (deletedIds.contains(pid) && p.optInt("keys_count", 0) == 0 && !p.optBoolean("oauth_connected", false)) {
                continue;
            }
            byId.put(pid, p);
        }
        for (int i = 0; i < cat.length(); i++) {
            JSONObject cp = cat.getJSONObject(i);
            String pid = cp.optString("id");
            if (deletedIds.contains(pid)) continue;
            if (byId.containsKey(pid)) {
                JSONObject existing = byId.get(pid);
                JSONArray curMods = existing.optJSONArray("models");
                JSONArray catMods = cp.optJSONArray("models");
                String lastSt = existing.optString("last_status", "");
                int curLen = curMods != null ? curMods.length() : 0;
                int catLen = catMods != null ? catMods.length() : 0;
                boolean isDefaultStaleSeed = (curLen == 0)
                        || (!existing.optBoolean("is_custom", false) && catLen > curLen && (curLen <= 3 || "untested".equals(lastSt) || lastSt.isEmpty()));
                if (isDefaultStaleSeed && catLen > 0) {
                    existing.put("models", catMods);
                    existing.put("models_count", catLen);
                }
                continue;
            }
            JSONObject copy = new JSONObject(cp.toString());
            List<String> keys = getProviderKeys(pid);
            JSONArray masked = new JSONArray();
            for (String k : keys) {
                masked.put(k.length() > 10 ? (k.substring(0, 6) + "..." + k.substring(k.length() - 4)) : "****");
            }
            String oauthTok = getSecret("oauth_token:" + pid);
            boolean googleScopeOk = !"google_oauth".equals(pid) || !keys.isEmpty() || hasGoogleLlmScope();
            boolean llmConn = !keys.isEmpty() || (googleScopeOk && !oauthTok.isEmpty());
            copy.put("enabled", true);
            copy.put("is_custom", false);
            copy.put("last_status", "catalog");
            copy.put("keys_count", keys.size());
            copy.put("keys_masked", masked);
            copy.put("oauth_connected", !oauthTok.isEmpty());
            copy.put("connected", llmConn);
            copy.put("llm_usable", llmConn);
            attachQuarantineInfo(copy, pid, keys, oauthTok, googleScopeOk);
            copy.put("models_count", copy.optJSONArray("models") != null ? copy.optJSONArray("models").length() : 0);
            byId.put(pid, copy);
        }
        JSONArray merged = new JSONArray();
        for (JSONObject p : byId.values()) merged.put(p);
        return merged;
    }

    public JSONArray getBootstrapProvidersSummary() throws JSONException {
        JSONArray all = listProviders();
        JSONArray slim = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject p = all.getJSONObject(i);
            boolean keep = p.optBoolean("connected") || p.optBoolean("is_custom") || i < 160;
            if (!keep) continue;
            JSONObject s = new JSONObject(p.toString());
            JSONArray ms = s.optJSONArray("models");
            JSONArray top = new JSONArray();
            if (ms != null) {
                for (int j = 0; j < Math.min(12, ms.length()); j++) top.put(ms.getJSONObject(j));
                s.put("models_count", ms.length());
            }
            s.put("models", top);
            slim.put(s);
        }
        return slim;
    }

    public String searchCatalogJson(String query, int limit) {
        try {
            String q = query == null ? "" : query.trim().toLowerCase();
            int cap = Math.max(10, Math.min(250, limit));
            JSONArray rawAll = listProviders();
            JSONArray all = new JSONArray();
            for (int i = 0; i < rawAll.length(); i++) {
                JSONObject p = rawAll.getJSONObject(i);
                if (p.optBoolean("connected")) all.put(p);
            }
            for (int i = 0; i < rawAll.length(); i++) {
                JSONObject p = rawAll.getJSONObject(i);
                if (!p.optBoolean("connected")) all.put(p);
            }
            JSONArray matchedProvs = new JSONArray();
            JSONArray matchedModels = new JSONArray();
            int totalMods = 0;
            for (int i = 0; i < all.length(); i++) {
                JSONObject p = all.getJSONObject(i);
                JSONArray ms = p.optJSONArray("models");
                int mc = ms != null ? ms.length() : 0;
                totalMods += mc;
                String pid = p.optString("id", "").toLowerCase();
                String pname = p.optString("name", "").toLowerCase();
                boolean provMatch = q.isEmpty() || pid.contains(q) || pname.contains(q);
                boolean modelMatchedInProv = false;
                if (ms != null) {
                    for (int j = 0; j < ms.length(); j++) {
                        JSONObject m = ms.getJSONObject(j);
                        String mid = m.optString("id", "");
                        String mname = m.optString("name", "");
                        boolean hit = q.isEmpty() ? j < 3 : (mid.toLowerCase().contains(q) || mname.toLowerCase().contains(q) || provMatch);
                        if (hit) {
                            modelMatchedInProv = true;
                            if (matchedModels.length() < cap) {
                                matchedModels.put(new JSONObject()
                                        .put("provider_id", p.optString("id"))
                                        .put("provider_name", p.optString("name"))
                                        .put("connected", p.optBoolean("connected"))
                                        .put("model_id", mid)
                                        .put("model_name", mname.isEmpty() ? mid : mname)
                                        .put("context", m.optInt("context", 65536)));
                            }
                        }
                    }
                }
                if ((provMatch || modelMatchedInProv) && matchedProvs.length() < cap) {
                    JSONObject sp = new JSONObject(p.toString());
                    JSONArray sample = new JSONArray();
                    if (ms != null) {
                        for (int j = 0; j < Math.min(6, ms.length()); j++) sample.put(ms.getJSONObject(j));
                    }
                    sp.put("models", sample);
                    sp.put("models_count", mc);
                    matchedProvs.put(sp);
                }
            }
            return new JSONObject()
                    .put("ok", true)
                    .put("total_providers", all.length())
                    .put("total_models", totalMods)
                    .put("providers", matchedProvs)
                    .put("models", matchedModels)
                    .toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"providers\":[],\"models\":[]}";
        }
    }

    public String getProviderFullModelsJson(String pid) {
        try {
            JSONObject p = getProvider(pid);
            if (p == null) return "{\"ok\":false,\"models\":[]}";
            return new JSONObject().put("ok", true).put("provider", p).put("models", p.optJSONArray("models")).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"models\":[]}";
        }
    }

    public JSONObject getProvider(String pid) throws JSONException {
        JSONArray arr = listProviders();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.getJSONObject(i);
            if (pid.equals(p.optString("id"))) return p;
        }
        return null;
    }

    public JSONObject addCustomProvider(String name, String baseUrl, String protocol, String defModel, String apiKey) throws JSONException {
        String pid = "custom_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String cleanUrl = baseUrl.trim().replaceAll("/+$", "");
        seedProvider(getWritableDatabase(), pid, name.trim(), name.trim(), "#06b6d4", protocol, "api_key",
                cleanUrl, cleanUrl + "/models", defModel, 40, new String[]{defModel});
        ContentValues cv = new ContentValues();
        cv.put("is_custom", 1);
        getWritableDatabase().update("providers", cv, "id=?", new String[]{pid});
        if (apiKey != null && !apiKey.trim().isEmpty()) addProviderKey(pid, apiKey);
        return getProvider(pid);
    }

    private boolean hasGoogleLlmScope() {
        String sc = getSecret("oauth_scopes:google_oauth").trim();
        return sc.contains("generative-language") || sc.contains("cloud-platform");
    }

    private void attachQuarantineInfo(JSONObject cfg, String pid, List<String> keys, String oauthTok, boolean googleScopeOk) {
        try {
            if ("google_oauth".equals(pid) && !oauthTok.isEmpty() && keys.isEmpty() && !googleScopeOk) {
                cfg.put("quarantined", true);
                cfg.put("quarantine_reason", "Google OAuth token is for YouTube/Drive only (missing generative-language scope)");
                return;
            }
            JSONObject bm = new JSONObject(getSetting("broken_providers_json", "{}"));
            JSONObject ent = bm.optJSONObject(pid);
            long now = System.currentTimeMillis();
            if (ent != null && ent.optLong("until", 0L) > now) {
                cfg.put("quarantined", true);
                cfg.put("quarantine_reason", ent.optString("reason", "Auth/quota failure"));
                cfg.put("quarantine_until", ent.optLong("until", 0L));
            } else {
                cfg.put("quarantined", false);
            }
        } catch (Exception ignored) {}
    }

    public void clearProviderBreakState(String pid) {
        if (pid == null || pid.trim().isEmpty()) return;
        String cleanPid = pid.trim();
        try {
            JSONObject bm = new JSONObject(getSetting("broken_providers_json", "{}"));
            if (bm.has(cleanPid)) {
                bm.remove(cleanPid);
                setSetting("broken_providers_json", bm.toString());
            }
            JSONObject sm = new JSONObject(getSetting("provider_fail_streaks_json", "{}"));
            if (sm.has(cleanPid)) {
                sm.remove(cleanPid);
                setSetting("provider_fail_streaks_json", sm.toString());
            }
            JSONObject cd = new JSONObject(getSetting("key_cooldowns_json", "{}"));
            List<String> rm = new ArrayList<>();
            java.util.Iterator<String> it = cd.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (k.startsWith(cleanPid + ":")) rm.add(k);
            }
            if (!rm.isEmpty()) {
                for (String k : rm) cd.remove(k);
                setSetting("key_cooldowns_json", cd.toString());
            }
        } catch (Exception ignored) {}
    }

    public JSONObject deleteProvider(String pid) throws JSONException {
        if (pid == null || pid.trim().isEmpty()) return new JSONObject().put("ok", false).put("error", "Empty provider ID");
        String cleanPid = pid.trim();
        setProviderKeys(cleanPid, new ArrayList<>());
        setSecret("oauth_token:" + cleanPid, "");
        setSecret("oauth_refresh:" + cleanPid, "");
        setSecret("oauth_scopes:" + cleanPid, "");
        setSecret("oauth_client:" + cleanPid, "");
        SQLiteDatabase wdb = getWritableDatabase();
        if (cleanPid.startsWith("custom_")) {
            wdb.delete("providers", "id=?", new String[]{cleanPid});
        } else {
            ContentValues cv = new ContentValues();
            cv.put("enabled", 0);
            cv.put("last_status", "deleted");
            wdb.update("providers", cv, "id=?", new String[]{cleanPid});
            setProviderDeletedFlag(cleanPid, true);
        }
        // Reset threads and settings off the deleted provider cleanly
        String fallbackProv = "auto";
        String fallbackModel = "auto";
        try {
            JSONArray rem = getBootstrapProvidersSummary();
            for (int i = 0; i < rem.length(); i++) {
                JSONObject p = rem.getJSONObject(i);
                String rpid = p.optString("id", "");
                if (!cleanPid.equals(rpid) && !"google_oauth".equals(rpid) && p.optBoolean("enabled", true) && p.optBoolean("connected", false)) {
                    fallbackProv = rpid;
                    fallbackModel = p.optString("default_model", "auto");
                    break;
                }
            }
        } catch (Exception ignored) {}
        if (cleanPid.equals(getSetting("active_provider", ""))) {
            setSetting("active_provider", fallbackProv);
            setSetting("active_model", fallbackModel);
        }
        ContentValues tv = new ContentValues();
        tv.put("active_provider", fallbackProv);
        tv.put("active_model", fallbackModel);
        wdb.update("threads", tv, "active_provider=?", new String[]{cleanPid});
        try {
            JSONObject bm = new JSONObject(getSetting("broken_providers_json", "{}"));
            if (bm.has(cleanPid)) {
                bm.remove(cleanPid);
                setSetting("broken_providers_json", bm.toString());
            }
        } catch (Exception ignored) {}
        return new JSONObject().put("ok", true).put("deleted", cleanPid)
                .put("fallback_provider", fallbackProv).put("fallback_model", fallbackModel);
    }

    public JSONArray getDeadModels(String providerId) {
        try {
            JSONObject map = new JSONObject(getSetting("dead_models", "{}"));
            JSONArray a = map.optJSONArray(providerId);
            return a != null ? a : new JSONArray();
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    public boolean pruneDeadModel(String providerId, String modelId) {
        if (providerId == null || modelId == null || "auto".equals(modelId)) return false;
        try {
            JSONObject deadMap = new JSONObject(getSetting("dead_models", "{}"));
            JSONArray plist = deadMap.optJSONArray(providerId);
            if (plist == null) plist = new JSONArray();
            boolean seen = false;
            for (int i = 0; i < plist.length(); i++) {
                if (modelId.equals(plist.optString(i))) seen = true;
            }
            if (!seen) plist.put(modelId);
            deadMap.put(providerId, plist);
            setSetting("dead_models", deadMap.toString());

            JSONObject prov = getProvider(providerId);
            if (prov == null) return false;
            JSONArray old = prov.optJSONArray("models");
            if (old == null) return false;
            JSONArray filtered = new JSONArray();
            boolean removed = false;
            for (int i = 0; i < old.length(); i++) {
                JSONObject m = old.getJSONObject(i);
                if (modelId.equals(m.optString("id"))) removed = true;
                else filtered.put(m);
            }
            if (removed) updateProviderModels(providerId, filtered, null, prov.optInt("last_latency_ms", 0));
            return removed;
        } catch (JSONException e) {
            return false;
        }
    }

    public void updateProviderModels(String pid, JSONArray models, String status, int latencyMs) {
        ensureCatalogProviderInDb(pid);
        ContentValues cv = new ContentValues();
        if (models != null) cv.put("models_json", models.toString());
        if (status != null) cv.put("last_status", status);
        cv.put("last_latency_ms", latencyMs);
        getWritableDatabase().update("providers", cv, "id=?", new String[]{pid});
    }

    public void saveMemory(String title, String content, String scope, String mode) {
        String cleanTitle = (title == null || title.trim().isEmpty()) ? "Memory" : title.trim();
        String cleanScope = (scope == null || scope.trim().isEmpty()) ? "global" : scope.trim();
        String cleanMode = (mode == null || mode.trim().isEmpty()) ? "always" : mode.trim();
        String cleanBody = content == null ? "" : content.trim();
        if (cleanBody.isEmpty()) return;

        String mid = "";
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id FROM memories WHERE scope=? AND LOWER(title)=LOWER(?)",
                new String[]{cleanScope, cleanTitle})) {
            if (c.moveToFirst()) mid = c.getString(0);
        }
        if (mid.isEmpty()) mid = UUID.randomUUID().toString().replace("-", "").substring(0, 12);

        ContentValues cv = new ContentValues();
        cv.put("id", mid);
        cv.put("scope", cleanScope);
        cv.put("project_name", "");
        cv.put("mode", cleanMode);
        cv.put("title", cleanTitle);
        cv.put("content", cleanBody);
        cv.put("updated_at", System.currentTimeMillis() / 1000.0);
        getWritableDatabase().insertWithOnConflict("memories", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public JSONArray deleteMemory(String id) throws JSONException {
        if (id != null && !id.trim().isEmpty()) {
            getWritableDatabase().delete("memories", "id=?", new String[]{id.trim()});
        }
        return listMemories();
    }

    public JSONArray searchMemories(String query, int limit) throws JSONException {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return listMemories();
        JSONArray arr = new JSONArray();
        String like = "%" + q + "%";
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT * FROM memories WHERE title LIKE ? OR content LIKE ? OR scope LIKE ? ORDER BY updated_at DESC LIMIT ?",
                new String[]{like, like, like, String.valueOf(Math.max(1, limit))})) {
            while (c.moveToNext()) arr.put(cursorRowToJson(c));
        }
        return arr;
    }

    public JSONArray listRecentThreadDigests(String excludeTid, int limit) throws JSONException {
        JSONArray arr = new JSONArray();
        String ex = excludeTid == null ? "" : excludeTid;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT t.id, t.title, t.project_name, tc.goal, tc.rolling_digest, tc.pending_step " +
                        "FROM threads t LEFT JOIN task_checkpoints tc ON t.id = tc.thread_id " +
                        "WHERE t.id != ? ORDER BY t.updated_at DESC LIMIT ?",
                new String[]{ex, String.valueOf(Math.max(1, limit))})) {
            while (c.moveToNext()) arr.put(cursorRowToJson(c));
        }
        return arr;
    }

    public String exportMemoriesBundleJson() throws JSONException {
        JSONObject bundle = new JSONObject();
        bundle.put("app", "JarvisOS");
        bundle.put("exported_at", System.currentTimeMillis() / 1000.0);
        bundle.put("memories", listMemories());
        bundle.put("skills", listSkills());
        bundle.put("slash_commands", listSlashCommands());
        bundle.put("notes", listNotes());
        return bundle.toString(2);
    }

    public int importMemoriesBundleJson(String raw) throws JSONException {
        JSONObject b = new JSONObject(raw);
        int count = 0;
        JSONArray mems = b.optJSONArray("memories");
        if (mems != null) {
            for (int i = 0; i < mems.length(); i++) {
                JSONObject m = mems.getJSONObject(i);
                saveMemory(m.optString("title", "Memory"), m.optString("content", ""), m.optString("scope", "global"), m.optString("mode", "always"));
                count++;
            }
        }
        JSONArray sks = b.optJSONArray("skills");
        if (sks != null) {
            for (int i = 0; i < sks.length(); i++) {
                JSONObject s = sks.getJSONObject(i);
                saveSkill(s.optString("name", ""), s.optString("description", ""), s.optString("instructions", ""));
            }
        }
        return count;
    }

    public JSONArray listMemories() throws JSONException {
        JSONArray arr = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM memories ORDER BY updated_at DESC", null)) {
            while (c.moveToNext()) arr.put(cursorRowToJson(c));
        }
        return arr;
    }

    public void saveNote(String title, String body) {
        ContentValues cv = new ContentValues();
        cv.put("id", UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        cv.put("title", title);
        cv.put("body", body);
        cv.put("updated_at", System.currentTimeMillis() / 1000.0);
        getWritableDatabase().insertWithOnConflict("notes", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public JSONArray listNotes() throws JSONException {
        JSONArray arr = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM notes ORDER BY updated_at DESC", null)) {
            while (c.moveToNext()) arr.put(cursorRowToJson(c));
        }
        return arr;
    }

    // --- Persistent Message Queue ---
    public JSONArray enqueueMessage(String threadId, String prompt, String attachmentsJson) {
        if (threadId == null || threadId.isEmpty() || prompt == null || prompt.trim().isEmpty()) {
            return listQueue(threadId == null ? "" : threadId);
        }
        int nextPos = 1;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT COALESCE(MAX(position), 0) FROM message_queue WHERE thread_id=?", new String[]{threadId})) {
            if (c.moveToFirst()) nextPos = c.getInt(0) + 1;
        }
        ContentValues cv = new ContentValues();
        cv.put("id", UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        cv.put("thread_id", threadId);
        cv.put("prompt", prompt.trim());
        cv.put("attachments_json", (attachmentsJson == null || attachmentsJson.isEmpty()) ? "[]" : attachmentsJson);
        cv.put("position", nextPos);
        cv.put("created_at", System.currentTimeMillis() / 1000.0);
        getWritableDatabase().insert("message_queue", null, cv);
        return listQueue(threadId);
    }

    public JSONArray listQueue(String threadId) {
        JSONArray arr = new JSONArray();
        if (threadId == null || threadId.isEmpty()) return arr;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT * FROM message_queue WHERE thread_id=? ORDER BY position ASC, created_at ASC",
                new String[]{threadId})) {
            while (c.moveToNext()) {
                JSONObject o = cursorRowToJson(c);
                try { o.put("attachments", new JSONArray(o.optString("attachments_json", "[]"))); }
                catch (Exception e) { o.put("attachments", new JSONArray()); }
                arr.put(o);
            }
        } catch (Exception ignored) {}
        return arr;
    }

    public JSONObject popNextQueued(String threadId) {
        JSONObject item = null;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT * FROM message_queue WHERE thread_id=? ORDER BY position ASC, created_at ASC LIMIT 1",
                new String[]{threadId})) {
            if (c.moveToFirst()) {
                item = cursorRowToJson(c);
                try { item.put("attachments", new JSONArray(item.optString("attachments_json", "[]"))); }
                catch (Exception e) { item.put("attachments", new JSONArray()); }
                getWritableDatabase().delete("message_queue", "id=?", new String[]{item.optString("id")});
            }
        } catch (Exception ignored) {}
        return item == null ? new JSONObject() : item;
    }

    public JSONArray promoteQueued(String threadId, String id) {
        int minPos = 1;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT COALESCE(MIN(position), 1) FROM message_queue WHERE thread_id=?", new String[]{threadId})) {
            if (c.moveToFirst()) minPos = c.getInt(0) - 1;
        }
        ContentValues cv = new ContentValues();
        cv.put("position", minPos);
        getWritableDatabase().update("message_queue", cv, "id=?", new String[]{id});
        return listQueue(threadId);
    }

    public JSONArray removeQueued(String threadId, String id) {
        getWritableDatabase().delete("message_queue", "id=?", new String[]{id});
        return listQueue(threadId);
    }

    public JSONArray clearQueue(String threadId) {
        getWritableDatabase().delete("message_queue", "thread_id=?", new String[]{threadId});
        return new JSONArray();
    }

    // --- Built-in + Jarvis AI (68+ Open/OAuth/RFC7591) MCP Servers Registry ---
    private synchronized JSONArray loadMcpCatalogFromAssets() {
        if (cachedMcpCatalog != null) return cachedMcpCatalog;
        JSONArray loaded = new JSONArray();
        Map<String, JSONObject> byId = new HashMap<>();
        try (GZIPInputStream gzis = new GZIPInputStream(appCtx.getAssets().open("mcp_catalog.json.gz"));
             BufferedReader br = new BufferedReader(new InputStreamReader(gzis, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder(1 << 20);
            String ln;
            while ((ln = br.readLine()) != null) sb.append(ln);
            loaded = new JSONArray(sb.toString());
            for (int i = 0; i < loaded.length(); i++) {
                JSONObject o = loaded.optJSONObject(i);
                if (o != null && !o.optString("id").isEmpty()) {
                    byId.put(o.optString("id"), o);
                }
            }
        } catch (Exception ignored) {}
        cachedMcpCatalog = loaded;
        cachedMcpMetaById = byId;
        return cachedMcpCatalog;
    }

    private void seedMcpServers(SQLiteDatabase db) {
        JSONArray mcpCat = loadMcpCatalogFromAssets();
        if (mcpCat.length() > 0) {
            db.beginTransaction();
            try (
                SQLiteStatement insStmt = db.compileStatement(
                    "INSERT OR IGNORE INTO mcp_servers (id, name, transport, command_or_url, auth_type, oauth_url, enabled, tools_count) VALUES (?,?,?,?,?,?,?,?)");
                SQLiteStatement updMeta = db.compileStatement(
                    "UPDATE mcp_servers SET name=?, auth_type=?, oauth_url=? WHERE id=? AND command_or_url NOT LIKE 'http://127.0.0.1%'");
                SQLiteStatement updUrl = db.compileStatement(
                    "UPDATE mcp_servers SET command_or_url=? WHERE id=? AND command_or_url NOT LIKE 'http://127.0.0.1%'")
            ) {
                for (int i = 0; i < mcpCat.length(); i++) {
                    JSONObject m = mcpCat.optJSONObject(i);
                    if (m == null) continue;
                    String id = m.optString("id", "");
                    if (id.isEmpty()) continue;
                    String name = m.optString("name", id);
                    String tr = m.optString("transport", "http");
                    String cmdUrl = m.optString("command_or_url", "");
                    String aType = m.optString("auth_type", "none");
                    String oUrl = m.optString("oauth_url", "");
                    insStmt.clearBindings();
                    insStmt.bindString(1, id);
                    insStmt.bindString(2, name);
                    insStmt.bindString(3, tr);
                    insStmt.bindString(4, cmdUrl);
                    insStmt.bindString(5, aType);
                    insStmt.bindString(6, oUrl);
                    insStmt.bindLong(7, m.optBoolean("enabled", false) ? 1L : 0L);
                    insStmt.bindLong(8, m.optInt("tools_count", 0));
                    insStmt.executeInsert();
                    if (m.optBoolean("curated", false)) {
                        updMeta.clearBindings();
                        updMeta.bindString(1, name);
                        updMeta.bindString(2, aType);
                        updMeta.bindString(3, oUrl);
                        updMeta.bindString(4, id);
                        updMeta.executeUpdateDelete();
                        if ("mcp_oauth".equals(aType) || "google_oauth".equals(aType)) {
                            updUrl.clearBindings();
                            updUrl.bindString(1, cmdUrl);
                            updUrl.bindString(2, id);
                            updUrl.executeUpdateDelete();
                        }
                    }
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            String legacyPlaceholder = "YOUR_" + "CLIENT_ID";
            db.execSQL("UPDATE mcp_servers SET oauth_url='google_oauth' WHERE oauth_url LIKE ?", new Object[]{"%" + legacyPlaceholder + "%"});
            return;
        }
        Object[][] packs = {
                {"jarvis_mcp", "JarvisOS Core Control", "builtin", "builtin://jarvis_mcp", "none", "", 67},
                {"jarvis_ai", "JARVIS AI Companion MCP (Voice / Orb / Screen Control)", "companion_mcp", "mcp://com.example.jarvis.auth.provider", "companion", "com.example.jarvis", 7},
                {"kaggle", "Kaggle Notebooks, GPU Kernels & Datasets MCP", "http", "kaggle://api/v1", "oauth_or_token", "https://www.kaggle.com/settings/account", 7},
                {"colab", "Google Colab GPU & Notebook Bridge MCP", "http", "colab://tunnel", "oauth_or_token", "https://colab.research.google.com/", 4},
                {"browser_mcp", "Autonomous Browser Controller", "builtin", "builtin://browser_mcp", "none", "", 18},
                {"terminal_mcp", "PTY Shell & Background Tasks", "builtin", "builtin://terminal_mcp", "none", "", 6},
                {"notes_mcp", "Notes & To-Do Manager", "builtin", "builtin://notes_mcp", "none", "", 9},
                {"theme_mcp", "Theme & Pet Studio Engine", "builtin", "builtin://theme_mcp", "none", "", 12},
                {"language_mcp", "Multi-Language Localization", "builtin", "builtin://language_mcp", "none", "", 14},
                {"custom_plugin_mcp", "Custom Plugins & Skills", "builtin", "builtin://custom_plugin_mcp", "none", "", 12},
                {"mini_app_mcp", "Mini-Apps Runtime Host", "builtin", "builtin://mini_app_mcp", "none", "", 19},
                {"checkpoints_mcp", "Project Checkpoints & Backups", "builtin", "builtin://checkpoints_mcp", "none", "", 4},
                {"android_automation_mcp", "Android UI Automation & Screen", "builtin", "builtin://android_automation_mcp", "none", "", 12},
                // Zero-Auth Open HTTP MCPs (Instant Connect - Jarvis AI Parity)
                {"context7", "Context7 Docs (Zero-Auth)", "http", "https://mcp.context7.com/mcp", "none", "", 4},
                {"cloudflare_docs", "Cloudflare Docs (Zero-Auth)", "http", "https://docs.mcp.cloudflare.com/mcp", "none", "", 4},
                {"exa", "Exa AI Search (Zero-Auth)", "http", "https://mcp.exa.ai/mcp", "none", "", 6},
                {"deepwiki", "DeepWiki GitHub Q&A (Zero-Auth)", "http", "https://mcp.deepwiki.com/mcp", "none", "", 4},
                {"gitmcp", "GitMCP Repo Docs (Zero-Auth)", "http", "https://gitmcp.io/docs", "none", "", 4},
                {"firecrawl", "Firecrawl Web Scraper (Zero-Auth)", "http", "https://mcp.firecrawl.dev/mcp", "none", "", 6},
                // Cloud OAuth 2.1 / RFC 7591 & Token MCPs (Jarvis AI Preset Store)
                {"github", "GitHub MCP (OAuth / PAT)", "http", "https://api.githubcopilot.com/mcp/", "oauth_or_token", "https://github.com/login/device", 40},
                {"vercel", "Vercel Deploy MCP (OAuth)", "http", "https://mcp.vercel.com/", "mcp_oauth", "https://mcp.vercel.com/", 100},
                {"stitch", "Google Stitch UI Design MCP (OAuth)", "http", "https://stitch.googleapis.com/mcp", "google_oauth", "google_oauth", 18},
                {"google_search_console", "Google Search Console & Analytics (OAuth)", "http", "https://searchconsole.googleapis.com/$discovery/rest", "google_oauth", "google_oauth", 12},
                {"google_drive", "Google Workspace (Drive / YouTube / Gmail)", "http", "https://www.googleapis.com/drive/v3", "google_oauth", "google_oauth", 16},
                {"notion", "Notion Workspace MCP (OAuth)", "http", "https://mcp.notion.com/mcp", "mcp_oauth", "https://mcp.notion.com/mcp", 14},
                {"linear", "Linear Issues MCP (OAuth)", "http", "https://mcp.linear.app/mcp", "mcp_oauth", "https://mcp.linear.app/mcp", 15},
                {"figma", "Figma Design MCP (OAuth / Token)", "http", "https://mcp.figma.com/mcp", "mcp_oauth", "https://mcp.figma.com/mcp", 14},
                {"canva", "Canva Design Studio MCP (OAuth)", "http", "https://mcp.canva.com/mcp", "mcp_oauth", "https://mcp.canva.com/mcp", 12},
                {"huggingface", "HuggingFace Models & Spaces MCP (OAuth)", "http", "https://huggingface.co/mcp", "mcp_oauth", "https://huggingface.co/mcp", 18},
                {"fal", "fal.ai Video & Image MCP (OAuth — Wan/Kling/Veo/LTX)", "http", "https://mcp.fal.ai/mcp-relay", "mcp_oauth", "https://mcp.fal.ai/mcp-relay", 12},
                {"replicate", "Replicate Video & AI MCP (OAuth — Wan2.2/LTX)", "http", "https://mcp.replicate.com/mcp", "mcp_oauth", "https://mcp.replicate.com/mcp", 14},
                {"runway", "Runway Gen-3/Gen-4 Video MCP (OAuth)", "http", "https://mcp.runwayml.com/mcp", "mcp_oauth", "https://mcp.runwayml.com/mcp", 10},
                {"higgsfield", "Higgsfield Cinema Video MCP (OAuth)", "http", "https://mcp.higgsfield.ai/mcp", "mcp_oauth", "https://mcp.higgsfield.ai/mcp", 10},
                {"hfspace_video", "HuggingFace ZeroGPU Video & FLUX MCP (@llmindset/mcp-hfspace — Daily Free)", "stdio", "npx -y @llmindset/mcp-hfspace --work-dir=/sdcard/Download zerogpu-aoti/wan2-2-fp8da-aoti-faster multimodalart/wan2-1-fast Lightricks/ltx-video-distilled zai-org/CogVideoX-2B-Space black-forest-labs/FLUX.1-schnell", "none", "", 10},
                {"pixverse", "PixVerse V7 Video MCP (Daily Free Credits)", "http", "https://mcp.pixverse.ai/mcp", "mcp_oauth", "https://mcp.pixverse.ai/mcp", 12},
                {"pollinations_hosted", "Pollinations Hosted AI MCP (Daily Free Pollen)", "http", "https://gen.pollinations.ai/mcp/pollinations", "mcp_oauth", "https://enter.pollinations.ai/keys", 26},
                {"pollinations_ffmpeg", "Pollinations Cloud FFmpeg MCP (Video Trim & Remix)", "http", "https://gen.pollinations.ai/mcp/ffmpeg", "mcp_oauth", "https://enter.pollinations.ai/keys", 8},
                {"openvideogen", "OpenVideoGenerator MCP (Kling/Hailuo/Luma/Hunyuan — Free Credits)", "http", "https://openvideogenerator.com/api/mcp", "oauth_or_token", "https://openvideogenerator.com/settings/apikeys", 8},
                {"heygen", "HeyGen AI Avatar Video MCP v1 (OAuth · Free Tier)", "http", "https://mcp.heygen.com/mcp/v1", "mcp_oauth", "https://mcp.heygen.com/mcp/v1", 14},
                {"apipod", "APIPod 270+ Video/Image MCP (OAuth — Wan/Veo/Kling)", "http", "https://api.apipod.ai/mcp", "mcp_oauth", "https://api.apipod.ai/mcp", 14},
                {"invideo", "InVideo AI Video & Editor MCP (OAuth · Free Credits)", "http", "https://mcp.invideo.io/mcp", "mcp_oauth", "https://mcp.invideo.io/mcp", 16},
                {"varg", "Varg AI Multi-Model Video MCP (OAuth — Kling/Veo/Seedance)", "http", "https://mcp.varg.ai/mcp", "mcp_oauth", "https://mcp.varg.ai/mcp", 14},
                {"varg_skills", "Varg Video Skills & FFmpeg Recipes MCP (Zero-Auth Free)", "http", "https://api.varg.ai/v2/skills/mcp", "none", "", 8},
                {"ghostviral", "GhostViral AI Faceless Reels & Shorts MCP (OAuth)", "http", "https://ghostviralai.com/mcp", "mcp_oauth", "https://ghostviralai.com/mcp", 12},
                {"pictory", "Pictory AI Script-to-Video MCP (OAuth · Free Trial)", "http", "https://mcp.pictory.ai/mcp", "mcp_oauth", "https://mcp.pictory.ai/mcp", 10},
                {"pollinations_mcp", "Pollinations AI Video, Image & Audio MCP (Zero-Auth Free)", "stdio", "npx -y @pollinations/model-context-protocol", "none", "", 10},
                {"remotion_mcp", "Remotion React & @remotion/three 3D Motion Video MCP (Zero-Auth Free)", "stdio", "npx -y remotion-mcp", "none", "", 10},
                {"video_gen_mcp", "AI Video Gen MCP (Free CogVideoX / Wan / Kling / Hailuo)", "stdio", "uvx --from git+https://github.com/kevinten-ai/mcp-video-gen.git mcp-video-gen", "oauth_or_token", "", 10},
                {"supabase", "Supabase Postgres & Edge MCP (OAuth)", "http", "https://mcp.supabase.com/mcp", "mcp_oauth", "https://mcp.supabase.com/mcp", 20},
                {"stripe", "Stripe Payments & Invoices MCP (OAuth)", "http", "https://mcp.stripe.com/", "mcp_oauth", "https://mcp.stripe.com/", 16},
                {"atlassian", "Atlassian Jira & Confluence MCP (OAuth)", "http", "https://mcp.atlassian.com/v1/mcp", "mcp_oauth", "https://mcp.atlassian.com/v1/mcp", 20},
                {"sentry", "Sentry Crash Traces MCP (OAuth)", "http", "https://mcp.sentry.dev/mcp", "mcp_oauth", "https://mcp.sentry.dev/mcp", 14},
                {"paypal", "PayPal Invoices & Orders MCP (OAuth)", "http", "https://mcp.paypal.com/mcp", "mcp_oauth", "https://mcp.paypal.com/mcp", 10},
                {"cloudflare", "Cloudflare Workers & R2 MCP (OAuth)", "http", "https://bindings.mcp.cloudflare.com/mcp", "mcp_oauth", "https://bindings.mcp.cloudflare.com/mcp", 22},
                {"neon", "Neon Serverless Postgres MCP (OAuth)", "http", "https://mcp.neon.tech/mcp", "mcp_oauth", "https://mcp.neon.tech/mcp", 14},
                {"prisma", "Prisma Postgres MCP (OAuth)", "http", "https://mcp.prisma.io/mcp", "mcp_oauth", "https://mcp.prisma.io/mcp", 12},
                {"netlify", "Netlify Deploy & Env MCP (OAuth)", "http", "https://netlify-mcp.netlify.app/mcp", "mcp_oauth", "https://netlify-mcp.netlify.app/mcp", 14},
                {"posthog", "PostHog Analytics MCP (OAuth)", "http", "https://mcp.posthog.com/mcp", "mcp_oauth", "https://mcp.posthog.com/mcp", 12},
                {"grafana", "Grafana Dashboards & Loki MCP (OAuth)", "http", "https://mcp.grafana.com/mcp", "mcp_oauth", "https://mcp.grafana.com/mcp", 16},
                {"honeycomb", "Honeycomb Tracing & SLOs MCP (OAuth)", "http", "https://mcp.honeycomb.io/mcp", "mcp_oauth", "https://mcp.honeycomb.io/mcp", 10},
                {"clickup", "ClickUp Tasks & Docs MCP (OAuth)", "http", "https://mcp.clickup.com/mcp", "mcp_oauth", "https://mcp.clickup.com/mcp", 14},
                {"monday", "Monday.com Boards MCP (OAuth)", "http", "https://mcp.monday.com/mcp", "mcp_oauth", "https://mcp.monday.com/mcp", 12},
                {"asana", "Asana Projects MCP (OAuth)", "http", "https://mcp.asana.com/sse", "mcp_oauth", "https://mcp.asana.com/sse", 12},
                {"todoist", "Todoist Tasks MCP (OAuth)", "http", "https://ai.todoist.net/mcp", "mcp_oauth", "https://ai.todoist.net/mcp", 10},
                {"intercom", "Intercom Conversations MCP (OAuth)", "http", "https://mcp.intercom.com/mcp", "mcp_oauth", "https://mcp.intercom.com/mcp", 10},
                {"zapier", "Zapier 7,000+ Apps MCP (OAuth)", "http", "https://mcp.zapier.com/api/mcp/mcp", "mcp_oauth", "https://mcp.zapier.com/api/mcp/mcp", 20},
                {"square", "Square Commerce & Orders MCP (OAuth)", "http", "https://mcp.squareup.com/sse", "mcp_oauth", "https://mcp.squareup.com/sse", 14},
                {"webflow", "Webflow Sites & CMS MCP (OAuth)", "http", "https://mcp.webflow.com/mcp", "mcp_oauth", "https://mcp.webflow.com/mcp", 14},
                {"apify", "Apify Actors & Scrapers MCP (OAuth)", "http", "https://mcp.apify.com/", "mcp_oauth", "https://mcp.apify.com/", 16},
                {"tavily", "Tavily AI Web Research MCP (OAuth)", "http", "https://mcp.tavily.com/mcp/", "oauth_or_token", "https://app.tavily.com/home", 6},
                {"slack", "Slack Workspace MCP (OAuth)", "http", "https://slack.com/api", "oauth_or_token", "https://slack.com/oauth/v2/authorize", 10},
                {"hubspot_mcp", "HubSpot CRM MCP (OAuth)", "http", "https://mcp.hubspot.com/anthropic", "mcp_oauth", "https://mcp.hubspot.com/anthropic", 14},
                {"box", "Box Cloud Files MCP (OAuth)", "http", "https://mcp.box.com/", "mcp_oauth", "https://mcp.box.com/", 10},
                {"render", "Render Cloud Hosting MCP (OAuth)", "http", "https://mcp.render.com/mcp", "mcp_oauth", "https://mcp.render.com/mcp", 12},
                {"ootto", "Ootto Instagram & Marketing MCP (OAuth)", "http", "https://mcp.ootto.ai/mcp", "mcp_oauth", "https://mcp.ootto.ai/mcp", 14},
                {"meta_official", "Meta Official Social & Dev MCP (OAuth)", "http", "https://mcp.facebook.com/devtools", "mcp_oauth", "https://mcp.facebook.com/devtools", 20},
                {"composio_rube", "Composio / Rube MCP (FB, IG & 500+ Apps)", "http", "https://connect.composio.dev/mcp", "mcp_oauth", "https://composio.dev/", 50},
                {"meta_mcp_server", "Meta Ecosystem MCP (FB Pages, IG, Threads — GitHub)", "stdio", "npx -y @oliverames/meta-mcp-server", "oauth_or_token", "https://github.com/oliverames/meta-mcp-server", 200},
                {"ig_mcp", "Instagram Business Graph MCP (GitHub)", "stdio", "npx -y @jlbadano/ig-mcp", "oauth_or_token", "https://github.com/jlbadano/ig-mcp", 18},
                {"facebook_pages_mcp", "Facebook Pages Auto-Post & Insights MCP (GitHub)", "stdio", "bash -lc \"[ -d ~/.jarvis-tools/facebook-mcp-server ] || git clone --depth 1 https://github.com/HagaiHen/facebook-mcp-server ~/.jarvis-tools/facebook-mcp-server; python3 ~/.jarvis-tools/facebook-mcp-server/server.py\"", "oauth_or_token", "https://github.com/HagaiHen/facebook-mcp-server", 16}
        };
        for (Object[] p : packs) {
            ContentValues cv = new ContentValues();
            cv.put("id", (String) p[0]);
            cv.put("name", (String) p[1]);
            cv.put("transport", (String) p[2]);
            cv.put("command_or_url", (String) p[3]);
            cv.put("auth_type", (String) p[4]);
            cv.put("oauth_url", (String) p[5]);
            cv.put("enabled", 1);
            cv.put("tools_count", (Integer) p[6]);
            db.insertWithOnConflict("mcp_servers", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
            String aType = (String) p[4];
            if ("mcp_oauth".equals(aType) || "google_oauth".equals(aType)) {
                db.execSQL("UPDATE mcp_servers SET command_or_url=?, auth_type=?, oauth_url=? WHERE id=? AND command_or_url NOT LIKE 'http://127.0.0.1%'",
                        new Object[]{p[3], aType, p[5], p[0]});
            }
        }
        String legacyPlaceholder = "YOUR_" + "CLIENT_ID";
        db.execSQL("UPDATE mcp_servers SET oauth_url='google_oauth' WHERE oauth_url LIKE ?", new Object[]{"%" + legacyPlaceholder + "%"});
    }

    public void upsertSyncedMcpServer(String sid, String name, String transport, String urlOrCmd, String authType, String oauthUrl, boolean enabled) {
        if (sid == null || sid.trim().isEmpty() || urlOrCmd == null || urlOrCmd.trim().isEmpty()) return;
        ContentValues cv = new ContentValues();
        cv.put("id", sid.trim());
        cv.put("name", (name == null || name.trim().isEmpty()) ? sid.trim() : name.trim());
        cv.put("transport", (transport == null || transport.trim().isEmpty()) ? "http" : transport.trim());
        cv.put("command_or_url", urlOrCmd.trim());
        cv.put("auth_type", (authType == null || authType.trim().isEmpty()) ? "oauth_or_token" : authType.trim());
        cv.put("oauth_url", oauthUrl == null ? "" : oauthUrl.trim());
        cv.put("enabled", enabled ? 1 : 0);
        cv.put("tools_count", 0);
        getWritableDatabase().insertWithOnConflict("mcp_servers", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
    }

    private void seedSlashCommands(SQLiteDatabase db) {
        String[][] cmds = {
                {"/aider", "Aider Coding Engine", "Inspect repository structure via list_files/grep_search, apply surgical edit_file changes, then verify via run_command: "},
                {"/search", "Live Web Search", "Use search_web and fetch_url to gather up-to-date facts and cite URLs: "},
                {"/term", "Terminal Command", "Execute cleanly via run_command and inspect actual output: "},
                {"/doctor", "Environment Diagnostics", "Run tool & storage diagnostics to inspect files access, bridge health, and shell tools."},
                {"/plan", "Architectural Plan", "Outline clear dependency-ordered steps first before making edits: "}
        };
        for (String[] c : cmds) {
            ContentValues cv = new ContentValues();
            cv.put("cmd", c[0]);
            cv.put("title", c[1]);
            cv.put("prompt_template", c[2]);
            cv.put("enabled", 1);
            db.insertWithOnConflict("slash_commands", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
        }
    }

    public JSONArray listSavedAccounts() throws JSONException {
        JSONArray arr = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM saved_accounts ORDER BY is_active DESC, last_used_at DESC", null)) {
            while (c.moveToNext()) {
                JSONObject o = cursorRowToJson(c);
                o.put("is_active", c.getInt(c.getColumnIndexOrThrow("is_active")) == 1);
                arr.put(o);
            }
        }
        return arr;
    }

    public JSONObject upsertSavedAccount(String email, String name, String provider, String planLabel, String tokenValue, boolean activate) throws JSONException {
        String cleanEmail = email == null ? "" : email.trim();
        String prov = (provider == null || provider.trim().isEmpty()) ? "google" : provider.trim();
        String aid = "acct_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        try (Cursor c = getReadableDatabase().rawQuery("SELECT id FROM saved_accounts WHERE provider=? AND lower(email)=lower(?)", new String[]{prov, cleanEmail})) {
            if (c.moveToFirst()) aid = c.getString(0);
        }
        String secretRef = "acct_tok:" + aid;
        if (tokenValue != null && !tokenValue.trim().isEmpty()) {
            setSecret(secretRef, tokenValue.trim());
            if ("google".equals(prov)) addProviderKey("gemini", tokenValue.trim());
        }
        SQLiteDatabase db = getWritableDatabase();
        if (activate) {
            ContentValues clear = new ContentValues();
            clear.put("is_active", 0);
            db.update("saved_accounts", clear, "provider=?", new String[]{prov});
        }
        ContentValues cv = new ContentValues();
        cv.put("id", aid);
        cv.put("provider", prov);
        cv.put("name", (name == null || name.trim().isEmpty()) ? cleanEmail : name.trim());
        cv.put("email", cleanEmail);
        cv.put("plan_label", (planLabel == null || planLabel.trim().isEmpty()) ? "Standard" : planLabel.trim());
        cv.put("secret_ref", secretRef);
        cv.put("is_active", activate ? 1 : 0);
        cv.put("last_used_at", System.currentTimeMillis() / 1000.0);
        db.insertWithOnConflict("saved_accounts", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        if (activate) applyActiveAccountSecret(aid, prov, name, cleanEmail, secretRef);
        return getSavedAccount(aid);
    }

    private void applyActiveAccountSecret(String aid, String prov, String name, String email, String secretRef) {
        if (name != null && !name.isEmpty()) setSetting("account_username", name);
        else if (email != null && !email.isEmpty()) setSetting("account_username", email);
        String tok = getSecret(secretRef);
        if (!tok.isEmpty()) {
            if ("google".equals(prov)) setSecret("oauth_token:google_oauth", tok);
            else setSecret("oauth_token:" + prov, tok);
        }
    }

    public JSONObject getSavedAccount(String aid) throws JSONException {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM saved_accounts WHERE id=?", new String[]{aid})) {
            if (c.moveToFirst()) {
                JSONObject o = cursorRowToJson(c);
                o.put("is_active", c.getInt(c.getColumnIndexOrThrow("is_active")) == 1);
                return o;
            }
        }
        return new JSONObject();
    }

    public JSONArray switchSavedAccount(String aid) throws JSONException {
        JSONObject cur = getSavedAccount(aid);
        if (!cur.has("id")) return listSavedAccounts();
        String prov = cur.optString("provider", "google");
        SQLiteDatabase db = getWritableDatabase();
        ContentValues off = new ContentValues();
        off.put("is_active", 0);
        db.update("saved_accounts", off, "provider=?", new String[]{prov});
        ContentValues on = new ContentValues();
        on.put("is_active", 1);
        on.put("last_used_at", System.currentTimeMillis() / 1000.0);
        db.update("saved_accounts", on, "id=?", new String[]{aid});
        applyActiveAccountSecret(aid, prov, cur.optString("name"), cur.optString("email"), cur.optString("secret_ref"));
        return listSavedAccounts();
    }

    public JSONArray signOutSavedAccount(String prov) throws JSONException {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues off = new ContentValues();
        off.put("is_active", 0);
        db.update("saved_accounts", off, "provider=?", new String[]{prov == null ? "google" : prov});
        if ("google".equals(prov)) setSecret("oauth_token:google_oauth", "");
        return listSavedAccounts();
    }

    public JSONArray deleteSavedAccount(String aid) throws JSONException {
        getWritableDatabase().delete("saved_accounts", "id=?", new String[]{aid});
        return listSavedAccounts();
    }

    public JSONArray listSkills() throws JSONException {
        JSONArray arr = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM skills ORDER BY updated_at DESC", null)) {
            while (c.moveToNext()) arr.put(cursorRowToJson(c));
        }
        return arr;
    }

    public JSONArray saveSkill(String name, String description, String instructions) throws JSONException {
        String cleanName = name == null ? "Skill" : name.trim();
        String sid = "";
        try (Cursor c = getReadableDatabase().rawQuery("SELECT id FROM skills WHERE LOWER(name)=LOWER(?)", new String[]{cleanName})) {
            if (c.moveToFirst()) sid = c.getString(0);
        } catch (Exception ignored) {}
        if (sid.isEmpty()) sid = "sk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        ContentValues cv = new ContentValues();
        cv.put("id", sid);
        cv.put("name", cleanName);
        cv.put("description", description == null ? "" : description.trim());
        cv.put("instructions", instructions == null ? "" : instructions.trim());
        cv.put("enabled", 1);
        cv.put("updated_at", System.currentTimeMillis() / 1000.0);
        getWritableDatabase().insertWithOnConflict("skills", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        return listSkills();
    }

    public void toggleSkill(String skillIdOrName, boolean enabled) {
        if (skillIdOrName == null || skillIdOrName.trim().isEmpty()) return;
        ContentValues cv = new ContentValues();
        cv.put("enabled", enabled ? 1 : 0);
        cv.put("updated_at", System.currentTimeMillis() / 1000.0);
        getWritableDatabase().update("skills", cv, "id=? OR LOWER(name)=LOWER(?)", new String[]{skillIdOrName, skillIdOrName});
    }

    private static final Set<String> CAP_STOPWORDS = new HashSet<>(Arrays.asList(
            "a", "an", "and", "app", "are", "as", "at", "banao", "banaye", "bhai", "bhi",
            "build", "by", "can", "chahiye", "code", "create", "de", "do", "for", "from",
            "hai", "hain", "hello", "help", "hey", "hi", "ho", "how", "i", "in", "is",
            "iski", "it", "jarvis", "jisse", "ka", "kaam", "kar", "kare", "karna", "karo",
            "ke", "ki", "ko", "kuch", "kya", "lagao", "like", "make", "me", "mein", "mera",
            "mere", "mujhe", "my", "nahin", "of", "on", "or", "par", "pe", "please", "run",
            "se", "set", "start", "taaki", "tarah", "test", "that", "the", "this", "to",
            "tu", "tum", "use", "using", "wala", "wale", "with", "wo", "ya", "ye", "you",
            "zarurat", "apni", "apne", "hisab", "khud", "automatic", "auto", "enable", "turn"
    ));

    private static final String[][] CAP_SYNONYMS = {
            {"monetag", "monetag", "ad", "ads", "monetization", "banner", "vignette", "push", "sdk"},
            {"openmontage", "openmontage", "montage", "reel", "reels", "shorts", "video", "edit"},
            {"ffmpeg", "ffmpeg", "xfade", "zoompan", "drawtext", "captions", "loudnorm", "crop", "subtitles", "concat", "probe", "reel", "kajisho5", "n0an", "bryanwhl"},
            {"remotion", "remotion", "remotion_three", "@remotion/three", "threecanvas", "motion", "animation", "video", "render"},
            {"threejs", "threejs", "three", "three.js", "threejs_3d", "threejs_hybrid", "webgl", "3d", "zach-3d-films", "zach-d-films", "low-poly", "breakdown", "map-route", "ps2", "sims", "roblox", "minecraft", "kurzgesagt", "stick-figure", "artemnovitckii"},
            {"video", "video", "videos", "reel", "reels", "shorts"},
            {"heygen", "heygen", "avatar", "talking", "lipsync", "dub"},
            {"invideo", "invideo", "seedance"},
            {"varg", "varg", "ffmpeg", "ugc"},
            {"ghostviral", "ghostviral", "faceless"},
            {"pictory", "pictory", "script to video"},
            {"pollinations", "pollinations", "pollination", "pollen", "seedance", "free video", "free image"},
            {"pixverse", "pixverse", "picverse", "v7 video"},
            {"openvideogen", "openvideogen", "kling", "hailuo", "luma", "hunyuan"},
            {"hfspace", "hfspace", "zerogpu", "wan2", "ltx", "cogvideo", "flux", "huggingface space"},
            {"vercel", "vercel", "deploy", "hosting"},
            {"github", "github", "git", "repo", "pr", "issue", "commit"},
            {"supabase", "supabase", "postgres", "database", "auth", "rls"},
            {"nextjs", "nextjs", "next", "react", "ssr", "frontend"},
            {"tailwind", "tailwind", "css", "ui", "styling"},
            {"playwright", "playwright", "browser", "scrape", "e2e", "automation"},
            {"canva", "canva", "poster", "thumbnail", "banner", "design"},
            {"figma", "figma", "mockup", "wireframe", "ui", "design"},
            {"elevenlabs", "elevenlabs", "voiceover", "dubbing", "tts", "voice", "audio"},
            {"fal", "fal", "wan", "kling", "veo", "flux"},
            {"stripe", "stripe", "payment", "checkout", "billing", "subscription"},
            {"cloudflare", "cloudflare", "worker", "workers", "r2", "wrangler"},
            {"flutter", "flutter", "dart", "apk", "mobile"},
            {"docker", "docker", "container", "compose", "kubernetes", "k8s"},
            {"security", "security", "audit", "owasp", "pentest", "vulnerability"},
            {"tdd", "tdd", "pytest", "unittest", "vitest", "test"},
            {"instagram", "instagram", "insta", "ig", "reels", "social", "ootto"},
            {"ootto", "ootto", "ooto", "otto", "instagram", "insta", "reel", "comment", "dm"},
            {"meta", "meta", "facebook", "fb", "instagram", "insta", "pages", "threads", "rube", "composio"},
            {"facebook", "facebook", "fb", "pages", "page", "messenger", "meta"},
            {"youtube", "youtube", "yt", "shorts", "upload", "channel"},
            {"telegram", "telegram", "miniapp", "bot"},
            {"shopify", "shopify", "ecommerce", "store"},
            {"notion", "notion", "docs", "wiki"},
            {"linear", "linear", "ticket", "sprint"},
            {"kaggle", "kaggle", "kernel", "kernels", "notebook", "dataset", "datasets", "competition", "p100", "t4"},
            {"colab", "colab", "colaboratory", "ipynb", "notebook", "jupyter", "trycloudflare", "tunnel"},
            {"jarvis_ai", "jarvis_ai", "jarvis", "companion", "orb", "voice", "accessibility"}
    };

    public List<String> extractCapabilityKeywords(String text) {
        List<String> seen = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) return seen;
        Matcher m = Pattern.compile("[a-z0-9][a-z0-9_.-]{1,32}").matcher(text.toLowerCase(Locale.US));
        while (m.find()) {
            String clean = m.group().replaceAll("^[._-]+|[._-]+$", "");
            if (clean.length() < 2 || CAP_STOPWORDS.contains(clean)) continue;
            if (!seen.contains(clean)) seen.add(clean);
            for (String[] row : CAP_SYNONYMS) {
                String anchor = row[0];
                for (int i = 1; i < row.length; i++) {
                    if (clean.equals(row[i])) {
                        if (!seen.contains(anchor)) seen.add(anchor);
                        break;
                    }
                }
            }
            if (seen.size() >= 18) break;
        }
        return seen;
    }

    public JSONObject findMcpServerByIdOrQuery(String sidOrQuery) throws JSONException {
        if (sidOrQuery == null || sidOrQuery.trim().isEmpty()) return null;
        JSONObject exact = getMcpServer(sidOrQuery);
        if (exact != null) return exact;
        String qLow = sidOrQuery.trim().toLowerCase(Locale.US);
        JSONArray all = listMcpServers();
        for (int i = 0; i < all.length(); i++) {
            JSONObject m = all.getJSONObject(i);
            if (qLow.equals(m.optString("id", "").toLowerCase(Locale.US))
                    || qLow.equals(m.optString("name", "").toLowerCase(Locale.US))) {
                return m;
            }
        }
        JSONObject fallback = null;
        for (int i = 0; i < all.length(); i++) {
            JSONObject m = all.getJSONObject(i);
            String mid = m.optString("id", "").toLowerCase(Locale.US);
            String mname = m.optString("name", "").toLowerCase(Locale.US);
            if (mid.contains(qLow) || mname.contains(qLow)) {
                if (m.optBoolean("curated", false)) return m;
                if (fallback == null) fallback = m;
            }
        }
        return fallback;
    }

    public JSONObject autoMatchCapabilitiesJson(String userText) throws JSONException {
        JSONArray activatedSkills = new JSONArray();
        JSONArray enabledMcps = new JSONArray();
        if ("0".equals(getSetting("auto_capabilities", "1"))) {
            return new JSONObject().put("ok", true).put("skills", activatedSkills).put("mcps", enabledMcps);
        }
        List<String> kws = extractCapabilityKeywords(userText);
        if (kws.isEmpty()) {
            return new JSONObject().put("ok", true).put("skills", activatedSkills).put("mcps", enabledMcps);
        }

        // 1) Re-enable matching disabled local SQLite skills
        Set<String> enabledSkillNames = new HashSet<>();
        JSONArray localSkills = listSkills();
        for (int i = 0; i < localSkills.length(); i++) {
            JSONObject sk = localSkills.getJSONObject(i);
            String sname = sk.optString("name", "");
            if (sk.optInt("enabled", 1) == 1) {
                enabledSkillNames.add(sname.toLowerCase(Locale.US));
                continue;
            }
            String hay = (sname + " " + sk.optString("description", "") + " " + sk.optString("instructions", "")).toLowerCase(Locale.US);
            for (String tk : kws) {
                if (hay.contains(tk)) {
                    toggleSkill(sk.optString("id", sname), true);
                    enabledSkillNames.add(sname.toLowerCase(Locale.US));
                    activatedSkills.put(sname);
                    break;
                }
            }
        }

        // 2) OR-score 13,990+ catalog items and auto-activate top <= 3
        JSONObject root = loadSkillsCatalogFromAssets();
        JSONArray items = root.optJSONArray("items");
        List<int[]> scoredSkills = new ArrayList<>();
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                String iid = it.optString("i", "").toLowerCase(Locale.US);
                String nm = it.optString("n", "").toLowerCase(Locale.US);
                String src = it.optString("s", "").toLowerCase(Locale.US);
                String catS = it.optString("c", "").toLowerCase(Locale.US);
                String desc = it.optString("d", "").toLowerCase(Locale.US);
                int sc = 0;
                int hits = 0;
                for (String tk : kws) {
                    if (iid.equals(tk) || nm.equals(tk)) {
                        sc += 48; hits++;
                    } else if (nm.contains("-" + tk) || nm.contains(tk + "-") || nm.contains("_" + tk) || nm.contains(tk + "_") || iid.contains(tk)) {
                        sc += 28; hits++;
                    } else if (nm.contains(tk) || src.contains(tk)) {
                        sc += 18; hits++;
                    } else if (catS.contains(tk)) {
                        sc += 10; hits++;
                    } else if (tk.length() >= 4 && desc.contains(tk)) {
                        sc += 6; hits++;
                    }
                }
                if (sc >= 28 || (hits >= 2 && sc >= 24)) {
                    if (src.contains("openmontage") || src.contains("monetag-tg-sdk") || src.contains("ecc")
                            || src.contains("superpowers") || src.contains("claude-plugins-official") || src.contains("awesome-openclaw-skills")) {
                        sc += 6;
                    }
                    scoredSkills.add(new int[]{sc, i});
                }
            }
        }
        scoredSkills.sort((a, b) -> Integer.compare(b[0], a[0]));
        int pickCap = 3;
        Set<String> pickedIds = new HashSet<>();
        if (items != null) {
            for (int[] pair : scoredSkills) {
                if (pickedIds.size() >= pickCap) break;
                JSONObject it = items.getJSONObject(pair[1]);
                String iid = it.optString("i", it.optString("n", ""));
                String sname = it.optString("n", iid);
                String keyLow = iid.toLowerCase(Locale.US);
                if (iid.isEmpty() || pickedIds.contains(keyLow)) continue;
                pickedIds.add(keyLow);
                if (!enabledSkillNames.contains(sname.toLowerCase(Locale.US))) {
                    activateCatalogSkillJson(iid, it.optString("k", ""));
                    enabledSkillNames.add(sname.toLowerCase(Locale.US));
                }
                activatedSkills.put(sname);
            }
        }

        // 3) Auto-enable top <= 3 matching MCP servers (curated prioritized)
        JSONArray allMcps = listMcpServers();
        List<int[]> mcpScored = new ArrayList<>();
        for (int i = 0; i < allMcps.length(); i++) {
            JSONObject m = allMcps.getJSONObject(i);
            if ("builtin".equals(m.optString("transport", ""))) continue;
            String mid = m.optString("id", "").toLowerCase(Locale.US);
            String mname = m.optString("name", "").toLowerCase(Locale.US);
            String catM = m.optString("category", "").toLowerCase(Locale.US);
            String descM = m.optString("description", "").toLowerCase(Locale.US);
            boolean curated = m.optBoolean("curated", false);
            int sc = 0;
            for (String tk : kws) {
                if (mid.equals(tk) || mid.equals(tk + "_mcp") || mid.equals(tk + "_api")) sc += 60;
                else if (mid.contains(tk) || (" " + mname + " ").contains(" " + tk + " ") || mname.contains("(" + tk)) sc += 34;
                else if (mname.contains(tk)) sc += 22;
                else if (catM.contains(tk) || (tk.length() >= 4 && descM.contains(tk))) sc += 10;
            }
            if (sc >= 28 || (curated && sc >= 22)) {
                if (curated) sc += 15;
                mcpScored.add(new int[]{sc, i});
            }
        }
        mcpScored.sort((a, b) -> Integer.compare(b[0], a[0]));
        int mcpPicked = 0;
        for (int[] pair : mcpScored) {
            if (mcpPicked >= 3) break;
            JSONObject m = allMcps.getJSONObject(pair[1]);
            String sid = m.optString("id", "");
            if (sid.isEmpty()) continue;
            if (!m.optBoolean("enabled", false)) {
                toggleMcpServer(sid, true);
            }
            enabledMcps.put(new JSONObject()
                    .put("id", sid)
                    .put("name", m.optString("name", sid))
                    .put("transport", m.optString("transport", "http")));
            mcpPicked++;
        }

        return new JSONObject().put("ok", true).put("skills", activatedSkills).put("mcps", enabledMcps);
    }

    private synchronized JSONObject loadSkillsCatalogFromAssets() {
        if (cachedSkillsCatalog != null) return cachedSkillsCatalog;
        JSONObject root = new JSONObject();
        try (GZIPInputStream gzis = new GZIPInputStream(appCtx.getAssets().open("skills_plugins_catalog.json.gz"));
             BufferedReader br = new BufferedReader(new InputStreamReader(gzis, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String ln;
            while ((ln = br.readLine()) != null) sb.append(ln);
            root = new JSONObject(sb.toString());
        } catch (Exception ignored) {}
        cachedSkillsCatalog = root;
        return cachedSkillsCatalog;
    }

    public JSONObject getSkillsCatalogStatsJson() {
        if (cachedSkillsCatalog == null) {
            try {
                return new JSONObject().put("total", 14003).put("skills", 12401).put("plugins", 549).put("agents", 1053).put("repos", 29);
            } catch (Exception ignored) {
                return new JSONObject();
            }
        }
        JSONObject stats = loadSkillsCatalogFromAssets().optJSONObject("stats");
        return stats != null ? stats : new JSONObject();
    }

    public JSONArray getFeaturedSkillReposJson() {
        if (cachedSkillsCatalog == null) return new JSONArray();
        JSONArray repos = loadSkillsCatalogFromAssets().optJSONArray("repos");
        return repos != null ? repos : new JSONArray();
    }

    private static String readSkillDocIfPresent(File f) {
        try {
            if (f == null || !f.isFile()) return "";
            byte[] buf = new byte[(int) Math.min(f.length(), 14000)];
            try (FileInputStream fis = new FileInputStream(f)) {
                int n = fis.read(buf);
                return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
            }
        } catch (Exception ignored) {
            return "";
        }
    }

    public JSONObject loadSkillPluginDetailJson(String itemId, String kind) throws JSONException {
        JSONObject root = loadSkillsCatalogFromAssets();
        JSONArray items = root.optJSONArray("items");
        String target = itemId == null ? "" : itemId.trim().toLowerCase(java.util.Locale.US);
        String kFilter = kind == null ? "" : kind.trim().toLowerCase(java.util.Locale.US);
        JSONObject match = null;
        if (items != null && !target.isEmpty()) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                if (!kFilter.isEmpty() && !"all".equals(kFilter) && !kFilter.equals(it.optString("k", "").toLowerCase(java.util.Locale.US))) {
                    continue;
                }
                if (target.equals(it.optString("i", "").toLowerCase(java.util.Locale.US))
                        || target.equals(it.optString("n", "").toLowerCase(java.util.Locale.US))) {
                    match = it;
                    break;
                }
            }
            if (match == null) {
                JSONObject sr = searchSkillsCatalogJson(itemId, kFilter.isEmpty() ? "all" : kFilter, 1, 0);
                JSONArray sItems = sr.optJSONArray("items");
                if (sItems != null && sItems.length() > 0) match = sItems.getJSONObject(0);
            }
        }
        String content = "";
        String resolvedPath = "";
        if (match != null) {
            String lp = match.optString("l", "");
            if (!lp.isEmpty()) {
                File f = new File(lp);
                for (File cand : f.isDirectory()
                        ? new File[]{new File(f, "SKILL.md"), new File(f, ".claude-plugin/plugin.json"), new File(f, "plugin.json"), new File(f, "README.md")}
                        : new File[]{f}) {
                    String txt = readSkillDocIfPresent(cand);
                    if (!txt.isEmpty()) {
                        content = txt;
                        resolvedPath = cand.getAbsolutePath();
                        break;
                    }
                }
            }
            if (content.isEmpty()) content = match.optString("d", "");
        }
        return new JSONObject()
                .put("ok", match != null)
                .put("entry", match != null ? match : new JSONObject().put("i", itemId).put("n", itemId).put("k", kind))
                .put("resolved_path", resolvedPath)
                .put("content", content);
    }

    public JSONObject searchSkillsCatalogJson(String query, String kind, int limit, int offset) throws JSONException {
        JSONObject root = loadSkillsCatalogFromAssets();
        JSONArray items = root.optJSONArray("items");
        String qLow = query == null ? "" : query.trim().toLowerCase(java.util.Locale.US);
        String kLow = kind == null ? "all" : kind.trim().toLowerCase(java.util.Locale.US);
        String[] toks = qLow.isEmpty() ? new String[0] : qLow.split("\\s+");
        int cap = Math.max(1, Math.min(100, limit <= 0 ? 40 : limit));
        int off = Math.max(0, offset);
        List<int[]> scored = new ArrayList<>();
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                String ik = it.optString("k", "skill").toLowerCase(java.util.Locale.US);
                if (!kLow.isEmpty() && !"all".equals(kLow) && !kLow.equals(ik)) continue;
                if (toks.length == 0) {
                    scored.add(new int[]{1, i});
                    continue;
                }
                String iid = it.optString("i", "").toLowerCase(java.util.Locale.US);
                String nm = it.optString("n", "").toLowerCase(java.util.Locale.US);
                String src = it.optString("s", "").toLowerCase(java.util.Locale.US);
                String catS = it.optString("c", "").toLowerCase(java.util.Locale.US);
                String desc = it.optString("d", "").toLowerCase(java.util.Locale.US);
                int sc = 0;
                boolean okAll = true;
                for (String tk : toks) {
                    if (tk.isEmpty()) continue;
                    if (iid.equals(tk) || nm.equals(tk)) sc += 40;
                    else if (iid.contains(tk) || nm.contains(tk)) sc += 18;
                    else if (src.contains(tk) || catS.contains(tk)) sc += 10;
                    else if (desc.contains(tk)) sc += 5;
                    else { okAll = false; break; }
                }
                if (okAll) scored.add(new int[]{sc, i});
            }
        }
        if (toks.length > 0) {
            scored.sort((a, b) -> Integer.compare(b[0], a[0]));
        }
        JSONArray page = new JSONArray();
        int end = Math.min(scored.size(), off + cap);
        if (items != null) {
            for (int idx = off; idx < end; idx++) {
                page.put(items.getJSONObject(scored.get(idx)[1]));
            }
        }
        return new JSONObject()
                .put("ok", true)
                .put("total", scored.size())
                .put("offset", off)
                .put("limit", cap)
                .put("items", page)
                .put("stats", getSkillsCatalogStatsJson())
                .put("repos", getFeaturedSkillReposJson());
    }

    public JSONObject activateCatalogSkillJson(String itemId, String kind) throws JSONException {
        JSONObject det = loadSkillPluginDetailJson(itemId, kind);
        if (!det.optBoolean("ok", false)) {
            return det.put("error", "Catalog item not found: " + itemId);
        }
        JSONObject ent = det.optJSONObject("entry");
        String sname = ent.optString("n", itemId);
        String sdesc = "[" + ent.optString("s", "catalog") + "] " + ent.optString("d", "");
        if (sdesc.length() > 240) sdesc = sdesc.substring(0, 240);
        String content = det.optString("content", ent.optString("d", ""));
        if (content.length() > 900) content = content.substring(0, 900);
        String rp = det.optString("resolved_path", "");
        String sinst = "Catalog " + ent.optString("k", "skill") + " '" + sname + "' (" + ent.optString("s", "") + "). "
                + (rp.isEmpty() ? "" : ("Path: " + rp + ". "))
                + (!ent.optString("u", "").isEmpty() ? ("URL: " + ent.optString("u") + ". ") : "")
                + content;
        JSONArray skills = saveSkill(sname, sdesc, sinst);
        return det.put("ok", true).put("activated", true).put("skills", skills);
    }

    public JSONArray deleteSkill(String sid) throws JSONException {
        getWritableDatabase().delete("skills", "id=?", new String[]{sid});
        return listSkills();
    }

    public JSONArray listSlashCommands() throws JSONException {
        JSONArray arr = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM slash_commands ORDER BY cmd ASC", null)) {
            while (c.moveToNext()) arr.put(cursorRowToJson(c));
        }
        return arr;
    }

    public JSONArray saveSlashCommand(String cmd, String title, String tmpl) throws JSONException {
        String clean = (cmd == null ? "" : cmd.trim());
        if (!clean.startsWith("/")) clean = "/" + clean;
        ContentValues cv = new ContentValues();
        cv.put("cmd", clean);
        cv.put("title", (title == null || title.trim().isEmpty()) ? clean : title.trim());
        cv.put("prompt_template", tmpl == null ? "" : tmpl.trim());
        cv.put("enabled", 1);
        getWritableDatabase().insertWithOnConflict("slash_commands", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        return listSlashCommands();
    }

    public JSONArray deleteSlashCommand(String cmd) throws JSONException {
        getWritableDatabase().delete("slash_commands", "cmd=?", new String[]{cmd});
        return listSlashCommands();
    }

    public JSONArray listRecentCheckpoints() throws JSONException {
        JSONArray arr = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT thread_id, message_id, file_path, existed, created_at FROM file_checkpoints ORDER BY created_at DESC LIMIT 40", null)) {
            while (c.moveToNext()) arr.put(cursorRowToJson(c));
        }
        return arr;
    }

    public JSONObject getPlatformVaultSummary() throws JSONException {
        JSONObject out = new JSONObject();
        int savedCount = 0;
        String[] plats = {"github", "vercel", "monetag", "unity_levelplay", "applovin", "itchio", "google_search_console"};
        for (String p : plats) {
            boolean has = !getSecret("plat:" + p).isEmpty();
            out.put(p, has);
            if (has) savedCount++;
        }
        out.put("_saved_count", savedCount);
        return out;
    }

    private static String resolveMcpTokenFromMap(Map<String, String> secMap, String sid) {
        if (sid == null || sid.isEmpty()) return "";
        String t = secMap.get("mcp_token:" + sid);
        if (t != null && !t.isEmpty()) return t;
        t = secMap.get("oauth_token:" + sid);
        if (t != null && !t.isEmpty()) return t;
        t = secMap.get("plat:" + sid);
        if (t != null && !t.isEmpty()) return t;
        if ("github".equals(sid)) {
            t = secMap.get("oauth_token:github_oauth");
            return t == null ? "" : t;
        }
        if ("hfspace_video".equals(sid) || sid.startsWith("hf_") || "huggingface".equals(sid)) {
            for (String k : new String[]{"mcp_token:huggingface", "oauth_token:huggingface", "plat:huggingface"}) {
                String hf = secMap.get(k);
                if (hf != null && !hf.isEmpty()) return hf;
            }
        }
        if (sid.startsWith("google_") || "stitch".equals(sid)) {
            String g = secMap.get("oauth_token:google_oauth");
            if (g != null && !g.isEmpty()) {
                String sc = secMap.get("oauth_scopes:google_oauth");
                if (sc == null || sc.isEmpty() || "stitch".equals(sid)
                        || ("google_drive".equals(sid) && sc.contains("drive"))
                        || ("google_search_console".equals(sid) && sc.contains("webmasters"))
                        || ("google_analytics".equals(sid) && sc.contains("analytics"))) {
                    return g;
                }
            }
        }
        return "";
    }

    public JSONArray listMcpServers() throws JSONException {
        loadMcpCatalogFromAssets();
        SQLiteDatabase db = getReadableDatabase();
        Map<String, String> secMap = new HashMap<>();
        try (Cursor sc = db.rawQuery(
                "SELECT key, value FROM secrets WHERE key LIKE 'mcp_token:%' OR key LIKE 'oauth_token:%' OR key LIKE 'plat:%' OR key='oauth_scopes:google_oauth'", null)) {
            while (sc.moveToNext()) secMap.put(sc.getString(0), sc.getString(1));
        } catch (Exception ignored) {}
        Map<String, String> probedMap = new HashMap<>();
        try (Cursor pc = db.rawQuery(
                "SELECT key, value FROM settings WHERE key LIKE 'mcp_probed:%'", null)) {
            while (pc.moveToNext()) probedMap.put(pc.getString(0), pc.getString(1));
        } catch (Exception ignored) {}
        JSONArray arr = new JSONArray();
        try (Cursor c = db.rawQuery("SELECT * FROM mcp_servers ORDER BY enabled DESC, transport ASC, id ASC", null)) {
            while (c.moveToNext()) {
                JSONObject o = cursorRowToJson(c);
                String sid = o.optString("id");
                String tok = resolveMcpTokenFromMap(secMap, sid);
                String authType = o.optString("auth_type", "none");
                boolean isBuiltin = "builtin".equals(o.optString("transport"));
                boolean hasTok = !tok.isEmpty();
                String pVal = probedMap.get("mcp_probed:" + sid);
                boolean probedLive = isBuiltin || (pVal != null && !pVal.isEmpty() && ("none".equals(authType) || hasTok));
                o.put("enabled", c.getInt(c.getColumnIndexOrThrow("enabled")) == 1);
                o.put("has_token", hasTok);
                o.put("probed_ready", probedLive);
                o.put("signed_in", isBuiltin || hasTok || ("http".equals(o.optString("transport")) && "none".equals(authType) && probedLive));
                JSONObject meta = cachedMcpMetaById != null ? cachedMcpMetaById.get(sid) : null;
                if (meta != null) {
                    o.put("category", meta.optString("category", "ai"));
                    o.put("description", meta.optString("description", o.optString("name")));
                    o.put("pricing_tier", meta.optString("pricing_tier", "none".equals(o.optString("auth_type")) ? "free" : "freemium"));
                    o.put("icon_url", meta.optString("icon_url", ""));
                    o.put("curated", meta.optBoolean("curated", false));
                } else {
                    o.put("category", "builtin".equals(o.optString("transport")) ? "builtin" : "custom");
                    o.put("description", o.optString("name"));
                    o.put("pricing_tier", "none".equals(o.optString("auth_type")) ? "free" : "freemium");
                    o.put("icon_url", "");
                    o.put("curated", true);
                }
                arr.put(o);
            }
        }
        return arr;
    }

    public int getMcpTotalCount() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM mcp_servers", null)) {
            if (c.moveToFirst()) return c.getInt(0);
        } catch (Exception ignored) {}
        return 0;
    }

    private JSONObject hydrateMcpRow(Cursor c, Map<String, String> secMap, Map<String, String> probedMap) throws JSONException {
        JSONObject o = cursorRowToJson(c);
        String sid = o.optString("id");
        String tok = resolveMcpTokenFromMap(secMap, sid);
        String authType = o.optString("auth_type", "none");
        boolean isBuiltin = "builtin".equals(o.optString("transport"));
        boolean hasTok = !tok.isEmpty();
        String pVal = probedMap.get("mcp_probed:" + sid);
        boolean probedLive = isBuiltin || (pVal != null && !pVal.isEmpty() && ("none".equals(authType) || hasTok));
        o.put("enabled", c.getInt(c.getColumnIndexOrThrow("enabled")) == 1);
        o.put("has_token", hasTok);
        o.put("probed_ready", probedLive);
        o.put("signed_in", isBuiltin || hasTok || ("http".equals(o.optString("transport")) && "none".equals(authType) && probedLive));
        JSONObject meta = cachedMcpMetaById != null ? cachedMcpMetaById.get(sid) : null;
        if (meta != null) {
            o.put("category", meta.optString("category", "ai"));
            o.put("description", meta.optString("description", o.optString("name")));
            o.put("pricing_tier", meta.optString("pricing_tier", "none".equals(o.optString("auth_type")) ? "free" : "freemium"));
            o.put("icon_url", meta.optString("icon_url", ""));
            o.put("curated", meta.optBoolean("curated", false));
        } else {
            o.put("category", "builtin".equals(o.optString("transport")) ? "builtin" : "custom");
            o.put("description", o.optString("name"));
            o.put("pricing_tier", "none".equals(o.optString("auth_type")) ? "free" : "freemium");
            o.put("icon_url", "");
            o.put("curated", true);
        }
        return o;
    }

    public JSONArray getBootstrapMcpSummaryJson() throws JSONException {
        SQLiteDatabase db = getReadableDatabase();
        Map<String, String> secMap = new HashMap<>();
        try (Cursor sc = db.rawQuery(
                "SELECT key, value FROM secrets WHERE key LIKE 'mcp_token:%' OR key LIKE 'oauth_token:%' OR key LIKE 'plat:%' OR key='oauth_scopes:google_oauth'", null)) {
            while (sc.moveToNext()) secMap.put(sc.getString(0), sc.getString(1));
        } catch (Exception ignored) {}
        Map<String, String> probedMap = new HashMap<>();
        try (Cursor pc = db.rawQuery(
                "SELECT key, value FROM settings WHERE key LIKE 'mcp_probed:%'", null)) {
            while (pc.moveToNext()) probedMap.put(pc.getString(0), pc.getString(1));
        } catch (Exception ignored) {}
        JSONArray arr = new JSONArray();
        try (Cursor c = db.rawQuery("SELECT * FROM mcp_servers WHERE enabled=1 OR transport='builtin' OR id IN ('kaggle','colab','jarvis_ai','canva','figma','github','vercel','huggingface','context7','exa','deepwiki','gitmcp','firecrawl','hfspace_video','ootto','monetag') ORDER BY enabled DESC, transport ASC, id ASC LIMIT 240", null)) {
            while (c.moveToNext()) {
                arr.put(hydrateMcpRow(c, secMap, probedMap));
            }
        }
        return arr;
    }

    public JSONArray listEnabledNonBuiltinMcpServers() throws JSONException {
        loadMcpCatalogFromAssets();
        SQLiteDatabase db = getReadableDatabase();
        Map<String, String> secMap = new HashMap<>();
        try (Cursor sc = db.rawQuery(
                "SELECT key, value FROM secrets WHERE key LIKE 'mcp_token:%' OR key LIKE 'oauth_token:%' OR key LIKE 'plat:%' OR key='oauth_scopes:google_oauth'", null)) {
            while (sc.moveToNext()) secMap.put(sc.getString(0), sc.getString(1));
        } catch (Exception ignored) {}
        Map<String, String> probedMap = new HashMap<>();
        JSONArray arr = new JSONArray();
        try (Cursor c = db.rawQuery("SELECT * FROM mcp_servers WHERE enabled=1 AND transport!='builtin' ORDER BY id ASC LIMIT 160", null)) {
            while (c.moveToNext()) arr.put(hydrateMcpRow(c, secMap, probedMap));
        }
        return arr;
    }

    public String searchMcpCatalogJson(String query, String filterMode, int limit, int offset) {
        try {
            loadMcpCatalogFromAssets();
            String q = query == null ? "" : query.trim().toLowerCase(Locale.US);
            String fm = filterMode == null ? "all" : filterMode.trim();
            JSONArray all = listMcpServers();
            List<JSONObject> matches = new ArrayList<>();
            for (int i = 0; i < all.length(); i++) {
                JSONObject m = all.getJSONObject(i);
                String hay = (m.optString("name", "") + " " + m.optString("id", "") + " " + m.optString("description", "") + " " + m.optString("category", "") + " " + m.optString("command_or_url", "")).toLowerCase(Locale.US);
                if (!q.isEmpty() && !hay.contains(q)) continue;
                String authT = m.optString("auth_type", "none");
                String tier = m.optString("pricing_tier", "none".equals(authT) ? "free" : "paid");
                String tr = m.optString("transport", "http");
                String sid = m.optString("id", "");
                String cu = m.optString("command_or_url", "");
                if ("daily_free".equals(fm) && !"daily_free".equals(tier)) continue;
                if ("colab_kaggle".equals(fm) && !(hay.contains("kaggle") || hay.contains("colab") || hay.contains("jupyter") || hay.contains("notebook") || "kaggle".equals(sid) || "colab".equals(sid) || "companion_mcp".equals(tr))) continue;
                if ("openapi".equals(fm) && !(sid.startsWith("openapi_") || cu.startsWith("openapi://"))) continue;
                if ("hf".equals(fm) && !(sid.startsWith("hf_") || cu.contains("mcp-hfspace") || cu.startsWith("hfmodel://"))) continue;
                if ("free".equals(fm) && !"free".equals(tier)) continue;
                if ("paid".equals(fm) && !("paid".equals(tier) || "freemium".equals(tier) || !"none".equals(authT))) continue;
                if ("video".equals(fm) && !(hay.contains("video") || hay.contains("image") || hay.contains("fal") || hay.contains("runway") || hay.contains("higgsfield") || hay.contains("pixverse") || hay.contains("heygen") || hay.contains("invideo") || hay.contains("varg") || hay.contains("pictory") || hay.contains("pollinations") || hay.contains("remotion") || hay.contains("hfspace") || hay.contains("zerogpu") || hay.contains("replicate") || hay.contains("luma") || hay.contains("kling") || hay.contains("veo") || hay.contains("minimax") || hay.contains("elevenlabs") || hay.contains("audio") || hay.contains("canva") || hay.contains("figma"))) continue;
                if ("social".equals(fm) && !(hay.contains("social") || hay.contains("insta") || hay.contains("facebook") || hay.contains("meta") || hay.contains("youtube") || hay.contains("tiktok") || hay.contains("twitter") || hay.contains("reddit") || hay.contains("linkedin") || hay.contains("telegram") || hay.contains("whatsapp") || hay.contains("discord") || hay.contains("slack"))) continue;
                if ("dev".equals(fm) && !("dev".equals(m.optString("category")) || "data".equals(m.optString("category")) || hay.contains("github") || hay.contains("vercel") || hay.contains("cloudflare") || hay.contains("supabase") || hay.contains("neon") || hay.contains("prisma") || hay.contains("postgres") || hay.contains("docker") || hay.contains("playwright") || hay.contains("linear") || hay.contains("gitmcp") || hay.contains("context7"))) continue;
                if ("oauth".equals(fm) && "none".equals(authT)) continue;
                if ("open".equals(fm) && !("http".equals(tr) && "none".equals(authT))) continue;
                if ("stdio".equals(fm) && !"stdio".equals(tr)) continue;
                if ("connected".equals(fm) && !m.optBoolean("signed_in", false)) continue;
                if ("builtin".equals(fm) && !"builtin".equals(tr)) continue;
                matches.add(m);
            }
            int off = Math.max(0, offset);
            int lim = Math.max(1, Math.min(120, limit));
            JSONArray slice = new JSONArray();
            for (int i = off; i < Math.min(matches.size(), off + lim); i++) slice.put(matches.get(i));
            return new JSONObject().put("ok", true).put("total", matches.size()).put("total_all", all.length()).put("items", slice).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"total\":0,\"items\":[]}";
        }
    }

    public JSONObject getMcpServer(String sid) throws JSONException {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM mcp_servers WHERE id=?", new String[]{sid})) {
            if (c.moveToFirst()) {
                JSONObject o = cursorRowToJson(c);
                String tok = getMcpAuthToken(sid);
                o.put("enabled", c.getInt(c.getColumnIndexOrThrow("enabled")) == 1);
                o.put("signed_in", "none".equals(o.optString("auth_type")) || !tok.isEmpty());
                return o;
            }
        }
        return null;
    }

    public String getMcpAuthToken(String sid) {
        String t = getSecret("mcp_token:" + sid);
        if (!t.isEmpty()) return t;
        t = getSecret("oauth_token:" + sid);
        if (!t.isEmpty()) return t;
        t = getSecret("plat:" + sid);
        if (!t.isEmpty()) return t;
        if ("github".equals(sid)) return getSecret("oauth_token:github_oauth");
        if (sid != null && ("hfspace_video".equals(sid) || sid.startsWith("hf_") || "huggingface".equals(sid))) {
            for (String k : new String[]{"mcp_token:huggingface", "oauth_token:huggingface", "plat:huggingface"}) {
                String hf = getSecret(k);
                if (!hf.isEmpty()) return hf;
            }
        }
        if ((sid != null && sid.startsWith("google_")) || "stitch".equals(sid)) {
            String g = getSecret("oauth_token:google_oauth");
            if (!g.isEmpty()) {
                String sc = getSecret("oauth_scopes:google_oauth");
                if (sc.isEmpty() || "stitch".equals(sid)
                        || ("google_drive".equals(sid) && sc.contains("drive"))
                        || ("google_search_console".equals(sid) && sc.contains("webmasters"))
                        || ("google_analytics".equals(sid) && sc.contains("analytics"))) {
                    return g;
                }
            }
        }
        return "";
    }

    public void toggleMcpServer(String sid, boolean enabled) {
        ContentValues cv = new ContentValues();
        cv.put("enabled", enabled ? 1 : 0);
        getWritableDatabase().update("mcp_servers", cv, "id=?", new String[]{sid});
    }

    public void updateMcpToolsCount(String sid, int count) {
        ContentValues cv = new ContentValues();
        cv.put("tools_count", count);
        getWritableDatabase().update("mcp_servers", cv, "id=?", new String[]{sid});
    }

    public JSONArray registerCustomMcp(String name, String url, String oauthUrl, String token) throws JSONException {
        String cleanName = (name == null || name.trim().isEmpty()) ? "Custom MCP" : name.trim();
        String baseSid = "mcp_" + cleanName.toLowerCase(Locale.US).replaceAll("[^a-z0-9]", "_");
        if (baseSid.length() > 20) baseSid = baseSid.substring(0, 20);
        String sid = baseSid;
        int n = 2;
        while (getMcpServer(sid) != null) {
            sid = baseSid + "_" + n;
            n++;
        }
        ContentValues cv = new ContentValues();
        cv.put("id", sid);
        cv.put("name", cleanName);
        cv.put("transport", url != null && (url.trim().startsWith("http://") || url.trim().startsWith("https://")) ? "http" : "stdio");
        cv.put("command_or_url", url == null ? "" : url.trim());
        cv.put("auth_type", (oauthUrl != null && !oauthUrl.trim().isEmpty()) || (token != null && !token.trim().isEmpty()) ? "oauth_or_token" : "none");
        cv.put("oauth_url", oauthUrl == null ? "" : oauthUrl.trim());
        cv.put("enabled", 1);
        cv.put("tools_count", 0);
        getWritableDatabase().insertWithOnConflict("mcp_servers", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        if (token != null && !token.trim().isEmpty()) setSecret("mcp_token:" + sid, token.trim());
        return listMcpServers();
    }

    public JSONArray cloneMcpAccount(String sourceId, String label) throws JSONException {
        JSONObject src = getMcpServer(sourceId);
        if (src == null) return listMcpServers();
        String baseId = sourceId.replaceAll("__acc\\d+$", "");
        int idx = 2;
        String newId = baseId + "__acc" + idx;
        while (getMcpServer(newId) != null) {
            idx++;
            newId = baseId + "__acc" + idx;
        }
        String tag = (label != null && !label.trim().isEmpty()) ? label.trim() : ("Account #" + idx);
        String baseName = src.optString("name", baseId).replaceAll("\\s*\\[Account #\\d+\\]$", "").trim();
        ContentValues cv = new ContentValues();
        cv.put("id", newId);
        cv.put("name", baseName + " [" + tag + "]");
        cv.put("transport", src.optString("transport", "http"));
        cv.put("command_or_url", src.optString("command_or_url", ""));
        cv.put("auth_type", src.optString("auth_type", "oauth_or_token"));
        cv.put("oauth_url", src.optString("oauth_url", ""));
        cv.put("enabled", 1);
        cv.put("tools_count", src.optInt("tools_count", 0));
        getWritableDatabase().insertWithOnConflict("mcp_servers", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        return listMcpServers();
    }

    public void disconnectMcpServer(String sid) {
        if (sid == null || sid.trim().isEmpty()) return;
        String clean = sid.trim();
        setSecret("mcp_token:" + clean, "");
        setSecret("mcp_refresh:" + clean, "");
        setSecret("oauth_token:" + clean, "");
        setSetting("mcp_probed:" + clean, "");
    }

    private JSONObject cursorRowToJson(Cursor c) throws JSONException {
        JSONObject o = new JSONObject();
        for (int i = 0; i < c.getColumnCount(); i++) {
            String col = c.getColumnName(i);
            int type = c.getType(i);
            if (type == Cursor.FIELD_TYPE_INTEGER) o.put(col, c.getLong(i));
            else if (type == Cursor.FIELD_TYPE_FLOAT) o.put(col, c.getDouble(i));
            else if (type == Cursor.FIELD_TYPE_STRING) o.put(col, c.getString(i));
            else o.put(col, JSONObject.NULL);
        }
        return o;
    }

    private JSONObject cursorJsonFromValues(String mid, String tid, String role, String content, String thought, long thoughtMs,
                                            JSONArray tcs, JSONArray trs, JSONArray ef, JSONArray steps, String pid, String midModel,
                                            double ts, int tokensIn, int tokensOut) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", mid);
        o.put("thread_id", tid);
        o.put("role", role);
        o.put("content", content == null ? "" : content);
        o.put("thought_text", thought == null ? "" : thought);
        o.put("thought_ms", thoughtMs);
        o.put("tool_calls", tcs == null ? new JSONArray() : tcs);
        o.put("tool_results", trs == null ? new JSONArray() : trs);
        o.put("edited_files", ef == null ? new JSONArray() : ef);
        o.put("steps", steps == null ? new JSONArray() : steps);
        o.put("provider_id", pid == null ? "" : pid);
        o.put("model_id", midModel == null ? "" : midModel);
        o.put("tokens_in", tokensIn);
        o.put("tokens_out", tokensOut);
        o.put("created_at", ts);
        return o;
    }

    public JSONArray enqueueSocialBatch(JSONArray items) throws JSONException {
        JSONArray inserted = new JSONArray();
        if (items == null || items.length() == 0) return inserted;
        SQLiteDatabase db = getWritableDatabase();
        double now = System.currentTimeMillis() / 1000.0;
        db.beginTransaction();
        try {
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                String id = it.optString("id", "").trim();
                if (id.isEmpty()) id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                ContentValues cv = new ContentValues();
                cv.put("id", id);
                cv.put("batch_id", it.optString("batch_id", ""));
                cv.put("scheduled_date", it.optString("scheduled_date", ""));
                cv.put("schedule_time", it.optString("schedule_time", "19:00"));
                cv.put("platforms", it.optString("platforms", "instagram,youtube"));
                cv.put("title", it.optString("title", "JarvisOS Video"));
                cv.put("caption", it.optString("caption", ""));
                cv.put("topic", it.optString("topic", ""));
                cv.put("source_ref", it.optString("source_ref", ""));
                cv.put("aspect", it.optInt("aspect", 0));
                cv.put("duration_sec", it.optInt("duration_sec", 16));
                cv.put("video_path", it.optString("video_path", ""));
                cv.put("video_uri", it.optString("video_uri", ""));
                cv.put("thumb_uri", it.optString("thumb_uri", ""));
                cv.put("status", it.optString("status", it.optString("video_path", "").isEmpty() ? "PENDING" : "RENDERED"));
                cv.put("ig_status", it.optString("ig_status", ""));
                cv.put("yt_status", it.optString("yt_status", ""));
                cv.put("fb_status", it.optString("fb_status", ""));
                cv.put("last_error", it.optString("last_error", ""));
                cv.put("retry_count", it.optInt("retry_count", 0));
                cv.put("created_at", now + i * 0.001);
                cv.put("updated_at", now);
                db.insertWithOnConflict("social_queue", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                JSONObject copy = new JSONObject(it.toString());
                copy.put("id", id);
                copy.put("status", cv.getAsString("status"));
                inserted.put(copy);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return inserted;
    }

    public JSONObject upsertSingleVideoToStudio(JSONObject rr) {
        if (rr == null || !rr.optBoolean("ok", false)) return null;
        try {
            String vp = rr.optString("video_path", "").trim();
            if (vp.isEmpty()) return null;
            String id = rr.optString("studio_id", "").trim();
            if (id.isEmpty()) {
                try (Cursor c = getReadableDatabase().rawQuery("SELECT id FROM social_queue WHERE video_path=? LIMIT 1", new String[]{vp})) {
                    if (c.moveToFirst()) id = c.getString(0);
                }
            }
            if (id.isEmpty()) id = "sp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            double now = System.currentTimeMillis() / 1000.0;
            String title = rr.optString("title", "JarvisOS Short").trim();
            String caption = rr.optString("caption", title + "\n#JarvisOS #Shorts #Reels").trim();
            String dPlats = getSetting("social_default_platforms", "instagram,youtube");
            String dTime = getSetting("social_schedule_time", "19:00");
            ContentValues cv = new ContentValues();
            cv.put("id", id);
            cv.put("batch_id", rr.optString("batch_id", "single"));
            cv.put("scheduled_date", rr.optString("scheduled_date", ""));
            cv.put("schedule_time", rr.optString("schedule_time", dTime));
            cv.put("platforms", rr.optString("platforms", dPlats));
            cv.put("title", title.length() > 110 ? title.substring(0, 110) : title);
            cv.put("caption", caption);
            cv.put("topic", rr.optString("topic", title));
            cv.put("source_ref", rr.optString("source_ref", ""));
            cv.put("aspect", rr.optInt("aspect", 0));
            cv.put("duration_sec", rr.optInt("duration_sec", 16));
            cv.put("video_path", vp);
            cv.put("video_uri", rr.optString("video_uri", ""));
            cv.put("thumb_uri", rr.optString("thumb_uri", ""));
            String schedDate = rr.optString("scheduled_date", "").trim();
            cv.put("status", schedDate.isEmpty() ? "DRAFT" : "RENDERED");
            cv.put("ig_status", "");
            cv.put("yt_status", "");
            cv.put("fb_status", "");
            cv.put("last_error", "");
            cv.put("retry_count", 0);
            cv.put("created_at", now);
            cv.put("updated_at", now);
            getWritableDatabase().insertWithOnConflict("social_queue", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            return getSocialPost(id);
        } catch (Exception ignored) {
            return null;
        }
    }

    public JSONArray listSocialQueue(String filterStatus, int limit) throws JSONException {
        JSONArray arr = new JSONArray();
        int lim = limit > 0 ? Math.min(limit, 500) : 250;
        String fs = filterStatus == null ? "all" : filterStatus.trim().toLowerCase(java.util.Locale.US);
        String orderBy = "ORDER BY CASE status WHEN 'WAITING_NET' THEN 0 WHEN 'UPLOADING' THEN 1 WHEN 'PENDING' THEN 2 WHEN 'RENDERED' THEN 3 WHEN 'DRAFT' THEN 4 WHEN 'PAUSED' THEN 5 WHEN 'FAILED' THEN 6 ELSE 7 END, " +
                "CASE WHEN TRIM(COALESCE(scheduled_date,''))='' THEN 1 ELSE 0 END ASC, scheduled_date ASC, schedule_time ASC, created_at DESC LIMIT ?";
        String where = "";
        String[] args;
        if ("scheduled".equals(fs)) {
            where = "WHERE status IN ('PENDING','RENDERED') AND TRIM(COALESCE(scheduled_date,'')) != '' ";
            args = new String[]{String.valueOf(lim)};
        } else if ("waiting_net".equals(fs) || "waiting".equals(fs)) {
            where = "WHERE status = 'WAITING_NET' ";
            args = new String[]{String.valueOf(lim)};
        } else if (!fs.isEmpty() && !"all".equals(fs)) {
            where = "WHERE status = ? ";
            args = new String[]{fs.toUpperCase(java.util.Locale.US), String.valueOf(lim)};
        } else {
            args = new String[]{String.valueOf(lim)};
        }
        String sql = "SELECT * FROM social_queue " + where + orderBy;
        try (Cursor c = getReadableDatabase().rawQuery(sql, args)) {
            while (c.moveToNext()) arr.put(cursorRowToJson(c));
        }
        return arr;
    }

    public JSONObject editSocialPostJson(String id, JSONObject fields) throws JSONException {
        if (id == null || id.trim().isEmpty() || fields == null) {
            return new JSONObject().put("ok", false).put("error", "Missing post_id");
        }
        JSONObject cur = getSocialPost(id.trim());
        if (cur == null) return new JSONObject().put("ok", false).put("error", "Post not found: " + id);

        ContentValues cv = new ContentValues();
        if (fields.has("title")) cv.put("title", fields.optString("title", "").trim());
        if (fields.has("caption") || fields.has("description")) {
            String desc = fields.has("caption") ? fields.optString("caption", "") : fields.optString("description", "");
            cv.put("caption", desc.trim());
        }
        if (fields.has("topic")) cv.put("topic", fields.optString("topic", "").trim());
        String newDate = fields.has("scheduled_date") ? fields.optString("scheduled_date", "").trim() : cur.optString("scheduled_date", "");
        if (fields.has("scheduled_date")) cv.put("scheduled_date", newDate);
        if (fields.has("schedule_time")) {
            String nt = fields.optString("schedule_time", "").trim();
            if (!nt.isEmpty()) cv.put("schedule_time", nt);
        }
        if (fields.has("platforms")) {
            String np = fields.optString("platforms", "").trim();
            if (!np.isEmpty()) cv.put("platforms", np);
        }
        if (fields.has("status")) {
            String st = fields.optString("status", "").trim().toUpperCase(java.util.Locale.US);
            if ("SCHEDULED".equals(st)) {
                if (newDate.isEmpty()) newDate = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date());
                cv.put("scheduled_date", newDate);
                st = cur.optString("video_path", "").trim().isEmpty() ? "PENDING" : "RENDERED";
            }
            if (!st.isEmpty()) cv.put("status", st);
            if ("PENDING".equals(st) || "RENDERED".equals(st) || "WAITING_NET".equals(st)) cv.put("last_error", "");
        } else if (fields.has("scheduled_date") && !newDate.isEmpty()
                && ("DRAFT".equalsIgnoreCase(cur.optString("status")) || "PAUSED".equalsIgnoreCase(cur.optString("status")))) {
            cv.put("status", cur.optString("video_path", "").trim().isEmpty() ? "PENDING" : "RENDERED");
            cv.put("last_error", "");
        } else if (fields.has("scheduled_date") && newDate.isEmpty()) {
            cv.put("status", "DRAFT");
        }
        if (cv.size() > 0) updateSocialPost(id.trim(), cv);
        return new JSONObject().put("ok", true).put("post", getSocialPost(id.trim()));
    }

    public int bulkSpreadSocialPosts(String postIdsJson, String startDate, String dailyTime, String platforms) {
        int updated = 0;
        try {
            java.util.List<String> targetIds = new java.util.ArrayList<>();
            if (postIdsJson != null && postIdsJson.trim().startsWith("[")) {
                JSONArray a = new JSONArray(postIdsJson);
                for (int i = 0; i < a.length(); i++) {
                    String pid = a.optString(i, "").trim();
                    if (!pid.isEmpty()) targetIds.add(pid);
                }
            }
            if (targetIds.isEmpty()) {
                try (Cursor c = getReadableDatabase().rawQuery(
                        "SELECT id FROM social_queue WHERE status IN ('DRAFT','PENDING','RENDERED','PAUSED','WAITING_NET') ORDER BY created_at ASC", null)) {
                    while (c.moveToNext()) targetIds.add(c.getString(0));
                }
            }
            if (targetIds.isEmpty()) return 0;
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US);
            java.util.Calendar cal = java.util.Calendar.getInstance();
            if (startDate != null && startDate.trim().matches("\\d{4}-\\d{2}-\\d{2}")) {
                cal.setTime(sdf.parse(startDate.trim()));
            }
            String dTime = (dailyTime != null && dailyTime.trim().matches("\\d{1,2}:\\d{2}")) ? dailyTime.trim() : getSetting("social_schedule_time", "19:00");
            String plats = (platforms != null && !platforms.trim().isEmpty()) ? platforms.trim() : getSetting("social_default_platforms", "instagram,youtube");
            double now = System.currentTimeMillis() / 1000.0;
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                for (int i = 0; i < targetIds.size(); i++) {
                    String dt = sdf.format(cal.getTime());
                    String pid = targetIds.get(i);
                    db.execSQL(
                            "UPDATE social_queue SET scheduled_date=?, schedule_time=?, platforms=?, " +
                                    "status = CASE WHEN TRIM(COALESCE(video_path,'')) != '' THEN 'RENDERED' ELSE 'PENDING' END, " +
                                    "last_error='', updated_at=? WHERE id=? AND status != 'UPLOADED'",
                            new Object[]{dt, dTime, plats, now, pid});
                    cal.add(java.util.Calendar.DAY_OF_YEAR, 1);
                    updated++;
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Exception ignored) {}
        return updated;
    }

    public int bulkUpdateSocialPosts(String filterStatus, JSONObject fields) {
        if (fields == null) return 0;
        int count = 0;
        try {
            JSONArray rows = listSocialQueue(filterStatus == null || filterStatus.isEmpty() ? "scheduled" : filterStatus, 500);
            String appendTag = fields.optString("append_hashtags", fields.optString("append_caption", "")).trim();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.getJSONObject(i);
                if ("UPLOADED".equalsIgnoreCase(r.optString("status"))) continue;
                JSONObject fCopy = new JSONObject(fields.toString());
                if (!appendTag.isEmpty()) {
                    String curCap = r.optString("caption", "").trim();
                    if (!curCap.contains(appendTag)) fCopy.put("caption", (curCap + "\n" + appendTag).trim());
                }
                JSONObject er = editSocialPostJson(r.optString("id"), fCopy);
                if (er.optBoolean("ok", false)) count++;
            }
        } catch (Exception ignored) {}
        return count;
    }

    public JSONObject getSocialPost(String id) throws JSONException {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM social_queue WHERE id=?", new String[]{id})) {
            if (c.moveToFirst()) return cursorRowToJson(c);
        }
        return null;
    }

    public void updateSocialPost(String id, ContentValues cv) {
        if (id == null || id.isEmpty() || cv == null) return;
        cv.put("updated_at", System.currentTimeMillis() / 1000.0);
        getWritableDatabase().update("social_queue", cv, "id=?", new String[]{id});
    }

    /**
     * Atomically transitions a post into UPLOADING state to prevent duplicate uploads
     * across overlapping AlarmManager, JobScheduler, and manual triggers.
     */
    public synchronized boolean claimSocialPost(String id, boolean allowRetryFailed) {
        if (id == null || id.isEmpty()) return false;
        SQLiteDatabase db = getWritableDatabase();
        double nowSec = System.currentTimeMillis() / 1000.0;
        double staleCutoff = nowSec - 900.0;
        try {
            db.execSQL(
                    "UPDATE social_queue SET status = CASE WHEN TRIM(COALESCE(video_path,'')) != '' THEN 'RENDERED' ELSE 'PENDING' END, " +
                            "updated_at = ? WHERE status = 'UPLOADING' AND updated_at < ?",
                    new Object[]{nowSec, staleCutoff});
        } catch (Exception ignored) {}
        ContentValues cv = new ContentValues();
        cv.put("status", "UPLOADING");
        cv.put("updated_at", nowSec);
        String where = allowRetryFailed
                ? "id=? AND status IN ('PENDING','RENDERED','WAITING_NET','FAILED','DRAFT','PAUSED')"
                : "id=? AND status IN ('PENDING','RENDERED','WAITING_NET')";
        return db.update("social_queue", cv, where, new String[]{id}) == 1;
    }

    public void deleteSocialPost(String id) {
        getWritableDatabase().delete("social_queue", "id=?", new String[]{id});
    }

    public void clearSocialQueue(String filterStatus) {
        if (filterStatus == null || filterStatus.isEmpty() || "all".equalsIgnoreCase(filterStatus)) {
            getWritableDatabase().delete("social_queue", null, null);
        } else {
            getWritableDatabase().delete("social_queue", "status=?", new String[]{filterStatus.toUpperCase()});
        }
    }

    public JSONArray getDueSocialPosts(String todayDate, String nowHm) throws JSONException {
        JSONArray arr = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT * FROM social_queue WHERE status IN ('PENDING','RENDERED','WAITING_NET') AND TRIM(COALESCE(scheduled_date,'')) != '' AND " +
                        "(scheduled_date < ? OR (scheduled_date = ? AND schedule_time <= ?)) " +
                        "ORDER BY CASE status WHEN 'WAITING_NET' THEN 0 ELSE 1 END, scheduled_date ASC, schedule_time ASC, created_at ASC LIMIT 6",
                new String[]{todayDate, todayDate, nowHm})) {
            while (c.moveToNext()) arr.put(cursorRowToJson(c));
        }
        return arr;
    }

    public boolean hasWaitingNetPosts() {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT 1 FROM social_queue WHERE status = 'WAITING_NET' LIMIT 1", null)) {
            return c.moveToFirst();
        } catch (Exception ignored) {
            return false;
        }
    }

    public JSONObject getSocialStatsJson() throws JSONException {
        JSONObject out = new JSONObject();
        int total = 0, pending = 0, rendered = 0, uploading = 0, uploaded = 0, failed = 0, waitingNet = 0, draft = 0, paused = 0;
        String nextDate = "", nextTitle = "";
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT status, COUNT(*) AS cnt FROM social_queue GROUP BY status", null)) {
            while (c.moveToNext()) {
                String st = c.getString(0);
                int cnt = c.getInt(1);
                total += cnt;
                if ("PENDING".equalsIgnoreCase(st)) pending += cnt;
                else if ("RENDERED".equalsIgnoreCase(st)) rendered += cnt;
                else if ("UPLOADING".equalsIgnoreCase(st)) uploading += cnt;
                else if ("UPLOADED".equalsIgnoreCase(st)) uploaded += cnt;
                else if ("WAITING_NET".equalsIgnoreCase(st)) waitingNet += cnt;
                else if ("DRAFT".equalsIgnoreCase(st)) draft += cnt;
                else if ("PAUSED".equalsIgnoreCase(st)) paused += cnt;
                else if ("FAILED".equalsIgnoreCase(st)) failed += cnt;
            }
        }
        try (Cursor c2 = getReadableDatabase().rawQuery(
                "SELECT scheduled_date, schedule_time, title FROM social_queue WHERE status IN ('PENDING','RENDERED','WAITING_NET') AND TRIM(COALESCE(scheduled_date,'')) != '' " +
                        "ORDER BY scheduled_date ASC, schedule_time ASC LIMIT 1", null)) {
            if (c2.moveToFirst()) {
                nextDate = c2.getString(0) + " " + c2.getString(1);
                nextTitle = c2.getString(2);
            }
        }
        out.put("total", total).put("pending", pending).put("rendered", rendered)
                .put("uploading", uploading).put("uploaded", uploaded).put("failed", failed)
                .put("waiting_net", waitingNet).put("draft", draft).put("paused", paused)
                .put("scheduled", pending + rendered)
                .put("next_run", nextDate).put("next_title", nextTitle);
        return out;
    }
}
