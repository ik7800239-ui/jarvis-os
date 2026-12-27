package com.israil.jarvisos;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Signature-verified Android Companion MCP Provider exposing JarvisOS
 * (`tools/list`, `tools/call`, `initialize`, `mcp_handshake`) exclusively to
 * companion apps signed by the same developer keystore (e.g. JARVIS AI `com.example.jarvis`).
 */
public class JarvisOsMcpProvider extends ContentProvider {
    public static final String AUTHORITY = "com.israil.jarvisos.mcp.provider";

    @Override
    public boolean onCreate() {
        return true;
    }

    private boolean isAuthorizedCaller() {
        Context ctx = getContext();
        if (ctx == null) return false;
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid()) return true;
        PackageManager pm = ctx.getPackageManager();
        String selfPkg = ctx.getPackageName();
        String callerPkg = getCallingPackage();
        if (callerPkg != null && !callerPkg.isEmpty()) {
            if (pm.checkSignatures(selfPkg, callerPkg) == PackageManager.SIGNATURE_MATCH) {
                return true;
            }
        }
        String[] pkgs = pm.getPackagesForUid(uid);
        if (pkgs == null || pkgs.length == 0) return false;
        for (String p : pkgs) {
            if (pm.checkSignatures(selfPkg, p) != PackageManager.SIGNATURE_MATCH) {
                return false;
            }
        }
        return true;
    }

    private static JSONObject prop(String type, String desc) throws Exception {
        return new JSONObject().put("type", type).put("description", desc);
    }

    private static JSONObject toolDef(String name, String desc, JSONObject props, String... req) throws Exception {
        JSONObject schema = new JSONObject().put("type", "object").put("properties", props);
        if (req != null && req.length > 0) {
            JSONArray r = new JSONArray();
            for (String s : req) r.put(s);
            schema.put("required", r);
        }
        return new JSONObject().put("name", name).put("description", desc).put("inputSchema", schema);
    }

    public static JSONArray buildMcpToolsList() {
        JSONArray tools = new JSONArray();
        try {
            tools.put(toolDef("jarvis_os_status",
                    "Get live JarvisOS IDE, 26,890+ MCPs, Skills, Bridge & Social Queue status.",
                    new JSONObject()));
            tools.put(toolDef("jarvis_os_mcp_search",
                    "Search JarvisOS's 26,890+ offline + live MCP catalog (e.g. kaggle, colab, pixverse, github, stripe).",
                    new JSONObject().put("query", prop("STRING", "Search query")),
                    "query"));
            tools.put(toolDef("jarvis_os_mcp_call",
                    "Invoke ANY MCP server connected inside JarvisOS (`pixverse`, `pollinations_hosted`, `kaggle`, `colab`, `github`, etc.).",
                    new JSONObject()
                            .put("server_id", prop("STRING", "Target MCP server id inside JarvisOS"))
                            .put("method", prop("STRING", "JSON-RPC method: tools/list or tools/call"))
                            .put("tool_name", prop("STRING", "Remote MCP tool name"))
                            .put("arguments", prop("OBJECT", "JSON object arguments")),
                    "server_id"));
            tools.put(toolDef("jarvis_os_terminal",
                    "Execute a shell/CLI command via JarvisOS local workspace or Termux Bridge.",
                    new JSONObject()
                            .put("command", prop("STRING", "Shell command to run"))
                            .put("cwd", prop("STRING", "Optional working directory")),
                    "command"));
            tools.put(toolDef("jarvis_os_coder",
                    "Run a coding, debugging, or project task on JarvisOS multi-provider / AGY engine.",
                    new JSONObject()
                            .put("prompt", prop("STRING", "Coding or project instruction"))
                            .put("cwd", prop("STRING", "Optional workspace folder"))
                            .put("open_ui", prop("BOOLEAN", "Bring JarvisOS UI to foreground")),
                    "prompt"));
            tools.put(toolDef("jarvis_os_create_video",
                    "Generate AI / Motion-Graphics video via JarvisOS Video Engine.",
                    new JSONObject()
                            .put("prompt", prop("STRING", "Video prompt or topic"))
                            .put("duration_sec", prop("INTEGER", "Duration in seconds (6..30)"))
                            .put("video_engine", prop("STRING", "Engine override or auto_cascade")),
                    "prompt"));
            tools.put(toolDef("jarvis_os_social_schedule",
                    "Inspect stats/queue or run due YouTube & Instagram scheduled posts inside JarvisOS.",
                    new JSONObject().put("op", prop("STRING", "One of: stats, list, run_due")),
                    "op"));
        } catch (Exception ignored) {}
        return tools;
    }

    private JSONObject buildMcpTextResult(Object idVal, JSONObject bodyObj) throws Exception {
        JSONObject item = new JSONObject().put("type", "text").put("text", bodyObj.toString());
        return new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", idVal == null ? 1 : idVal)
                .put("result", new JSONObject()
                        .put("content", new JSONArray().put(item))
                        .put("structuredContent", bodyObj));
    }

    private Bundle handleMcpRpc(String rpcRaw) {
        Bundle out = new Bundle();
        try {
            Context ctx = getContext();
            if (ctx == null) {
                out.putString("json", "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32603,\"message\":\"Null context\"}}");
                return out;
            }
            JSONObject req = new JSONObject((rpcRaw == null || rpcRaw.trim().isEmpty()) ? "{}" : rpcRaw.trim());
            Object idVal = req.has("id") ? req.get("id") : 1;
            String method = req.optString("method", "tools/list");
            JSONObject params = req.optJSONObject("params");
            if (params == null) params = new JSONObject();

            if ("initialize".equals(method)) {
                JSONObject res = new JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", idVal)
                        .put("result", new JSONObject()
                                .put("protocolVersion", "2024-11-05")
                                .put("capabilities", new JSONObject().put("tools", new JSONObject()))
                                .put("serverInfo", new JSONObject().put("name", "jarvis-os-mcp").put("version", AgentNativeEngine.BRIDGE_VERSION)));
                out.putString("json", res.toString());
                out.putBoolean("ok", true);
                return out;
            }
            if ("tools/list".equals(method)) {
                JSONArray t = buildMcpToolsList();
                out.putString("json", new JSONObject().put("jsonrpc", "2.0").put("id", idVal)
                        .put("result", new JSONObject().put("tools", t)).toString());
                out.putInt("tools_count", t.length());
                out.putBoolean("ok", true);
                return out;
            }
            if (!"tools/call".equals(method)) {
                out.putString("json", new JSONObject().put("jsonrpc", "2.0").put("id", idVal)
                        .put("error", new JSONObject().put("code", -32601).put("message", "Unknown MCP method: " + method)).toString());
                return out;
            }

            JarvisRuntimeHost host = JarvisRuntimeHost.get(ctx);
            JarvisDbHelper db = host.db;
            AgentNativeEngine engine = host.engine;
            String tName = params.optString("name", "").trim();
            JSONObject tArgs = params.optJSONObject("arguments");
            if (tArgs == null) tArgs = new JSONObject();
            JSONObject resultObj = new JSONObject();

            if ("jarvis_os_status".equals(tName) || tName.isEmpty()) {
                JSONObject stats = db.getCatalogStatsJson();
                JSONArray mcps = db.listMcpServers();
                int connMcps = 0;
                for (int i = 0; i < mcps.length(); i++) {
                    if (mcps.optJSONObject(i) != null && mcps.optJSONObject(i).optBoolean("signed_in", false)) connMcps++;
                }
                resultObj.put("ok", true)
                        .put("package", ctx.getPackageName())
                        .put("version", AgentNativeEngine.BRIDGE_VERSION)
                        .put("bridge_url", engine.getActiveBridgeBaseUrl())
                        .put("catalog_stats", stats)
                        .put("mcp_total", mcps.length())
                        .put("mcp_connected", connMcps)
                        .put("social_stats", db.getSocialStatsJson());
            } else if ("jarvis_os_mcp_search".equals(tName)) {
                String q = tArgs.optString("query", "").toLowerCase(java.util.Locale.US).trim();
                JSONArray mcps = db.listMcpServers();
                JSONArray hits = new JSONArray();
                for (int i = 0; i < mcps.length(); i++) {
                    JSONObject m = mcps.optJSONObject(i);
                    if (m == null) continue;
                    String hay = (m.optString("id") + " " + m.optString("name") + " " + m.optString("description")).toLowerCase(java.util.Locale.US);
                    if (q.isEmpty() || hay.contains(q)) {
                        hits.put(new JSONObject()
                                .put("id", m.optString("id"))
                                .put("name", m.optString("name"))
                                .put("transport", m.optString("transport"))
                                .put("signed_in", m.optBoolean("signed_in", false)));
                        if (hits.length() >= 25) break;
                    }
                }
                resultObj.put("ok", true).put("query", q).put("count", hits.length()).put("matches", hits);
            } else if ("jarvis_os_mcp_call".equals(tName)) {
                String sid = tArgs.optString("server_id", "").trim();
                String subM = tArgs.optString("method", "tools/call").trim();
                String subT = tArgs.optString("tool_name", "").trim();
                JSONObject subArgs = tArgs.optJSONObject("arguments");
                if (subArgs == null) subArgs = new JSONObject();
                resultObj = engine.callMcpServer(sid, subM, subT, subArgs);
            } else if ("jarvis_os_terminal".equals(tName)) {
                String cmd = tArgs.optString("command", "").trim();
                String cwd = tArgs.optString("cwd", "").trim();
                if (cmd.isEmpty()) {
                    resultObj.put("ok", false).put("error", "Missing command");
                } else {
                    String rawShell = engine.executeShellCommand(cmd, cwd, 60, false, "");
                    resultObj = rawShell.trim().startsWith("{")
                            ? new JSONObject(rawShell.trim())
                            : new JSONObject().put("ok", true).put("output", rawShell);
                }
            } else if ("jarvis_os_coder".equals(tName)) {
                String prompt = tArgs.optString("prompt", "").trim();
                String cwd = tArgs.optString("cwd", "").trim();
                boolean openUi = tArgs.optBoolean("open_ui", false);
                if (prompt.isEmpty()) {
                    resultObj.put("ok", false).put("error", "Missing prompt");
                } else {
                    Intent br = new Intent(JarvisCoderReceiver.ACTION_RUN_CODER_TASK);
                    br.setPackage(ctx.getPackageName());
                    br.putExtra("prompt", prompt);
                    br.putExtra("cwd", cwd);
                    br.putExtra("open_ui", openUi);
                    br.putExtra("source_pkg", getCallingPackage() != null ? getCallingPackage() : "com.example.jarvis");
                    ctx.sendBroadcast(br);
                    resultObj.put("ok", true).put("dispatched", true)
                            .put("message", "Dispatched task to JarvisOS Coder engine" + (openUi ? " & opening UI." : " in background."));
                }
            } else if ("jarvis_os_create_video".equals(tName)) {
                String prompt = tArgs.optString("prompt", "JarvisOS Short").trim();
                int dur = Math.max(6, Math.min(30, tArgs.optInt("duration_sec", 16)));
                String ve = tArgs.optString("video_engine", "");
                if (!ve.isEmpty()) JarvisSocialEngine.applyVoiceAndVideoOverrides(db, "", ve, prompt);
                resultObj = JarvisSocialEngine.renderSingleStyledVideo(ctx, db, engine, prompt, "", 0, dur, "", "");
            } else if ("jarvis_os_social_schedule".equals(tName)) {
                String op = tArgs.optString("op", "stats").trim().toLowerCase(java.util.Locale.US);
                if ("run_due".equals(op)) {
                    resultObj = JarvisSocialEngine.runDueTodayPosts(ctx, db, engine, 2);
                } else if ("list".equals(op)) {
                    resultObj.put("ok", true).put("stats", db.getSocialStatsJson()).put("queue", db.listSocialQueue("all", 30));
                } else {
                    resultObj.put("ok", true).put("stats", db.getSocialStatsJson());
                }
            } else {
                resultObj.put("ok", false).put("error", "Unknown JarvisOS MCP tool: " + tName);
            }

            out.putString("json", buildMcpTextResult(idVal, resultObj).toString());
            out.putBoolean("ok", resultObj.optBoolean("ok", true));
        } catch (Exception e) {
            try {
                out.putString("json", new JSONObject().put("jsonrpc", "2.0").put("id", 1)
                        .put("error", new JSONObject().put("code", -32603).put("message", String.valueOf(e.getMessage()))).toString());
            } catch (Exception ignored) {}
            out.putBoolean("ok", false);
        }
        return out;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!isAuthorizedCaller()) {
            throw new SecurityException("Caller signature mismatch for JarvisOsMcpProvider");
        }
        if ("mcp_rpc".equals(method)) {
            return handleMcpRpc(arg);
        }
        if ("mcp_handshake".equals(method)) {
            Bundle b = new Bundle();
            Context ctx = getContext();
            if (ctx != null) {
                try {
                    JarvisDbHelper db = JarvisRuntimeHost.get(ctx).db;
                    db.toggleMcpServer("jarvis_ai", true);
                    db.setSecret("mcp_token:jarvis_ai", "companion_sig_linked");
                    int peerCnt = 7;
                    try {
                        JSONObject peerInfo = new JSONObject((arg == null || arg.trim().isEmpty()) ? "{}" : arg);
                        if (peerInfo.has("tools")) peerCnt = Math.max(1, peerInfo.getJSONArray("tools").length());
                    } catch (Exception ignored) {}
                    db.updateMcpToolsCount("jarvis_ai", peerCnt);
                    db.setSetting("mcp_probed:jarvis_ai", String.valueOf(peerCnt));
                    MainActivity.dispatchCompanionMcpUpdatedToUi();
                } catch (Exception ignored) {}
            }
            JSONArray tools = buildMcpToolsList();
            b.putBoolean("ok", true);
            b.putString("package", ctx != null ? ctx.getPackageName() : "com.israil.jarvisos");
            b.putString("version", AgentNativeEngine.BRIDGE_VERSION);
            b.putString("tools_json", tools.toString());
            b.putInt("tools_count", tools.length());
            return b;
        }
        if ("mcp_disconnect".equals(method)) {
            Context ctx = getContext();
            if (ctx != null) {
                try {
                    JarvisRuntimeHost.get(ctx).db.disconnectMcpServer("jarvis_ai");
                    MainActivity.dispatchCompanionMcpUpdatedToUi();
                } catch (Exception ignored) {}
            }
            Bundle b = new Bundle();
            b.putBoolean("ok", true);
            return b;
        }
        return new Bundle();
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        if (!isAuthorizedCaller()) {
            throw new SecurityException("Caller signature mismatch for JarvisOsMcpProvider");
        }
        MatrixCursor mc = new MatrixCursor(new String[]{"ok", "version", "tools_count"});
        mc.addRow(new Object[]{1, AgentNativeEngine.BRIDGE_VERSION, buildMcpToolsList().length()});
        return mc;
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/vnd.com.israil.jarvisos.mcp";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) { return null; }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
