package com.israil.jarvisos;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.text.Html;
import android.util.Base64;

import com.israil.jarvisos.media.HttpJson;
import com.israil.jarvisos.media.VideoRenderer2D;
import com.israil.jarvisos.media.WatermarkRemoverEngine;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Full standalone Multi-Provider + Auto-Switch + Token-Diet + Self-Controlling Browser Agent Engine on Android.
 */
public class AgentNativeEngine {

    public interface BrowserBridge {
        String runBrowserAction(String op, String url, String ref, String text, String script);
        default String getLocalRpcUrl() { return ""; }
        default String getLocalRpcToken() { return ""; }
        default String getLocalMcpUrl() { return ""; }
        default String generateGoogleFlowVideoJson(String prompt, int aspectMode, String outMp4Path) {
            return "{\"ok\":false,\"error\":\"GeckoView unavailable\"}";
        }
    }

    public interface TurnProgressListener {
        void onEvent(String threadId, JSONObject event);
    }

    private final Context ctx;
    private final JarvisDbHelper db;
    private volatile BrowserBridge browserBridge;
    private final Map<String, Long> cooldowns = new HashMap<>();
    private final Map<String, ShellTask> tasks = new ConcurrentHashMap<>();
    private volatile boolean cancelled = false;
    private volatile HttpURLConnection activeConn = null;
    private volatile Process activeShellProc = null;
    private volatile Thread activeTurnThread = null;
    private volatile String activeAgyJobId = "";
    private volatile String activeAgyBridgeUrl = "";
    private volatile Process activeNativeAgyProc = null;
    private volatile Process nativeAgyLoginProc = null;
    private final Object nativeAgyLock = new Object();
    private volatile JSONObject nativeAgyLoginState = new JSONObject();
    private volatile JSONObject nativeAgyCache = new JSONObject();
    private volatile long nativeAgyCacheAt = 0L;
    private volatile boolean nativeAgyRefreshing = false;
    private volatile List<JSONObject> activeTurnMedia = new ArrayList<>();
    private volatile long lastBridgeUpgradeMs = 0L;
    private volatile long lastTermuxWakeMs = 0L;
    private final Object bridgeUpgradeLock = new Object();
    private volatile JSONObject turnAutoCaps = new JSONObject();
    public static final String BRIDGE_VERSION = "8.5.0";
    private final ThreadLocal<Integer> subagentDepth = new ThreadLocal<Integer>() {
        @Override protected Integer initialValue() { return 0; }
    };

    public boolean isBusyWithAgyJob() {
        return activeAgyJobId != null && !activeAgyJobId.isEmpty();
    }
    private final ExecutorService fastPool = Executors.newCachedThreadPool();
    private volatile List<String> cachedLiveBridges = Collections.emptyList();
    private volatile long cachedLiveBridgesAt = 0L;
    private volatile String cachedActiveAgyUrl = "";
    private volatile long cachedActiveAgyAt = 0L;

    public void invalidateBridgeCaches() {
        cachedLiveBridgesAt = 0L;
        cachedActiveAgyAt = 0L;
        cachedActiveAgyUrl = "";
    }

    private static boolean isReadOnlyTool(String tName) {
        return "read_file".equals(tName) || "list_files".equals(tName) || "find_files".equals(tName)
                || "grep_search".equals(tName) || "code_symbols".equals(tName)
                || "search_web".equals(tName) || "fetch_url".equals(tName);
    }

    private static class ShellTask {
        String id;
        String command;
        String cwd;
        Process proc;
        OutputStream stdin;
        final List<String> logs = new ArrayList<>();
        volatile boolean done = false;
        volatile int exitCode = -1;
    }

    public AgentNativeEngine(Context ctx, JarvisDbHelper db, BrowserBridge browserBridge) {
        this.ctx = ctx;
        this.db = db;
        this.browserBridge = browserBridge;
    }

    public void setBrowserBridge(BrowserBridge browserBridge) {
        if (browserBridge != null) this.browserBridge = browserBridge;
    }

    public BrowserBridge getBrowserBridge() {
        return browserBridge;
    }

    public void cancelTurn() {
        requestStop();
    }

    public void requestStop() {
        cancelled = true;
        final HttpURLConnection conn = activeConn;
        final Process shellProc = activeShellProc;
        final Process natAgy = activeNativeAgyProc;
        final Thread turnThread = activeTurnThread;
        final String agyJob = activeAgyJobId;
        final String agyBridge = activeAgyBridgeUrl;
        activeConn = null;
        activeShellProc = null;
        activeNativeAgyProc = null;
        activeAgyJobId = "";
        activeAgyBridgeUrl = "";
        if (shellProc != null) {
            try { shellProc.destroyForcibly(); } catch (Exception ignored) {}
        }
        if (natAgy != null) {
            try { natAgy.destroyForcibly(); } catch (Exception ignored) {}
        }
        if (agyJob != null && !agyJob.isEmpty()) {
            new Thread(() -> {
                try {
                    if (agyBridge != null && !agyBridge.isEmpty()) {
                        bridgePostAt(agyBridge, "/api/agy/stop", new JSONObject().put("id", agyJob), 2500);
                    } else {
                        String b = getActiveBridgeBaseUrl();
                        if (!b.isEmpty()) {
                            bridgePostJson("/api/agy/stop", new JSONObject().put("id", agyJob), 2500);
                        }
                    }
                } catch (Exception ignored) {}
            }, "jarvis-stop-agy").start();
        }
        if (turnThread != null) {
            try { turnThread.interrupt(); } catch (Exception ignored) {}
        }
        if (conn != null) {
            new Thread(() -> {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }, "jarvis-stop-http").start();
        }
    }

    static class HttpResp {
        int code;
        String body;
        int latencyMs;
        String mcpSessionId = "";
        String wwwAuthenticate = "";
    }

    private interface SseEventConsumer {
        void onEvent(String eventName, String dataLine) throws Exception;
    }

    private HttpResp httpStreamSse(String urlStr, String bodyJson, Map<String, String> headers, int timeoutMs, SseEventConsumer consumer) throws Exception {
        if (cancelled) throw new IllegalStateException("Stopped by user");
        long t0 = System.currentTimeMillis();
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        activeConn = conn;
        try {
            conn.setRequestMethod("POST");
            conn.setInstanceFollowRedirects(true);
            conn.setUseCaches(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("User-Agent", "JarvisOS-Android/1.0");
            conn.setRequestProperty("Connection", "keep-alive");
            conn.setRequestProperty("Accept", "text/event-stream, application/json");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            if (bodyJson != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bodyJson.getBytes(StandardCharsets.UTF_8));
                }
            }
            if (cancelled) throw new IllegalStateException("Stopped by user");
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String ctype = conn.getContentType() != null ? conn.getContentType().toLowerCase() : "";
            boolean isSse = code < 400 && (ctype.contains("text/event-stream") || urlStr.contains("alt=sse"));
            StringBuilder rawBuf = new StringBuilder();
            if (is != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line;
                    String curEvent = "";
                    StringBuilder dataAcc = new StringBuilder();
                    boolean sawAnySseData = false;
                    while ((line = br.readLine()) != null) {
                        if (cancelled) throw new IllegalStateException("Stopped by user");
                        if (!isSse) {
                            rawBuf.append(line).append('\n');
                            continue;
                        }
                        if (line.startsWith("event:")) {
                            curEvent = line.substring(6).trim();
                        } else if (line.startsWith("data:")) {
                            sawAnySseData = true;
                            if (dataAcc.length() > 0) dataAcc.append('\n');
                            dataAcc.append(line.substring(5).trim());
                        } else if (line.isEmpty()) {
                            if (dataAcc.length() > 0) {
                                String payloadLine = dataAcc.toString();
                                dataAcc.setLength(0);
                                if (!"[DONE]".equals(payloadLine) && consumer != null) {
                                    consumer.onEvent(curEvent, payloadLine);
                                }
                                curEvent = "";
                            }
                        } else if (!sawAnySseData) {
                            rawBuf.append(line).append('\n');
                        }
                    }
                    if (isSse && dataAcc.length() > 0) {
                        String payloadLine = dataAcc.toString();
                        if (!"[DONE]".equals(payloadLine) && consumer != null) {
                            consumer.onEvent(curEvent, payloadLine);
                        }
                    }
                }
            }
            HttpResp r = new HttpResp();
            r.code = code;
            r.body = rawBuf.toString();
            r.latencyMs = (int) (System.currentTimeMillis() - t0);
            return r;
        } finally {
            if (activeConn == conn) activeConn = null;
        }
    }

    HttpResp httpCall(String urlStr, String method, String bodyJson, Map<String, String> headers, int timeoutMs) throws Exception {
        return httpCallRaw(urlStr, method, bodyJson, headers, timeoutMs, true);
    }

    HttpResp httpCallRaw(String urlStr, String method, String bodyJson, Map<String, String> headers, int timeoutMs, boolean honorCancel) throws Exception {
        if (honorCancel && cancelled) throw new IllegalStateException("Stopped by user");
        long t0 = System.currentTimeMillis();
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        activeConn = conn;
        try {
            conn.setRequestMethod(method);
            conn.setInstanceFollowRedirects(true);
            conn.setUseCaches(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("User-Agent", "JarvisOS-Android/1.0");
            conn.setRequestProperty("Connection", "keep-alive");
            boolean hasAccept = false;
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if ("accept".equalsIgnoreCase(e.getKey())) hasAccept = true;
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            if (!hasAccept) conn.setRequestProperty("Accept", "application/json");
            if (bodyJson != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bodyJson.getBytes(StandardCharsets.UTF_8));
                }
            }
            if (honorCancel && cancelled) throw new IllegalStateException("Stopped by user");
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (is != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (honorCancel && cancelled) throw new IllegalStateException("Stopped by user");
                        sb.append(line).append('\n');
                    }
                }
            }
            HttpResp r = new HttpResp();
            r.code = code;
            r.body = sb.toString();
            r.latencyMs = (int) (System.currentTimeMillis() - t0);
            String msid = conn.getHeaderField("Mcp-Session-Id");
            if (msid == null) msid = conn.getHeaderField("mcp-session-id");
            r.mcpSessionId = msid == null ? "" : msid.trim();
            String wa = conn.getHeaderField("WWW-Authenticate");
            r.wwwAuthenticate = wa == null ? "" : wa.trim();
            return r;
        } finally {
            if (activeConn == conn) activeConn = null;
        }
    }

    private String pickKey(String pid) {
        List<String> cands = getOrderedAuthCandidates(pid);
        return cands.isEmpty() ? "" : cands.get(0);
    }

    private Map<String, Long> loadPersistedCooldowns() {
        Map<String, Long> map = new HashMap<>(cooldowns);
        try {
            String raw = db.getSetting("key_cooldowns_json", "{}");
            if (raw != null && raw.trim().startsWith("{")) {
                JSONObject j = new JSONObject(raw);
                long now = System.currentTimeMillis();
                Iterator<String> it = j.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    long v = j.optLong(k, 0L);
                    if (v > now && (!map.containsKey(k) || map.get(k) < v)) map.put(k, v);
                }
            }
        } catch (Exception ignored) {}
        return map;
    }

    private void recordKeyCooldown(String pid, String key, long ttlMs) {
        if (pid == null || key == null || key.trim().isEmpty()) return;
        long exp = System.currentTimeMillis() + ttlMs;
        String ck = pid + ":" + key.trim();
        cooldowns.put(ck, exp);
        try {
            JSONObject j = new JSONObject();
            long now = System.currentTimeMillis();
            for (Map.Entry<String, Long> e : loadPersistedCooldowns().entrySet()) {
                if (e.getValue() > now) j.put(e.getKey(), e.getValue());
            }
            j.put(ck, exp);
            db.setSetting("key_cooldowns_json", j.toString());
        } catch (Exception ignored) {}
    }

    private String summarizeKeyErrorShort(String msg) {
        String low = (msg == null ? "" : msg).toLowerCase(Locale.US);
        if (low.contains("429") || low.contains("quota") || low.contains("rate")) return "HTTP 429 Quota/Rate";
        if (low.contains("api_key_invalid") || low.contains("api key not valid") || low.contains("invalid api key")) return "Invalid Key (400)";
        if (low.contains("403")) return "HTTP 403 Forbidden";
        if (low.contains("401")) return "HTTP 401 Unauth";
        if (low.contains("402") || low.contains("credit")) return "HTTP 402 Credits";
        if (low.contains("timeout") || low.contains("timed out")) return "Timeout";
        if (low.contains("connect") || low.contains("unknownhost")) return "Network Error";
        return "Failed";
    }

    private int healProviderKeysOnSuccess(String pid, String workingKey, List<String> softFailedKeys, List<String> deadInvalidKeys) {
        int removed = 0;
        try {
            if (workingKey == null || workingKey.trim().isEmpty()) return 0;
            List<String> cur = db.getProviderKeys(pid);
            if (cur.size() <= 1) return 0;
            Set<String> deadSet = new HashSet<>(deadInvalidKeys);
            Set<String> softSet = new HashSet<>(softFailedKeys);
            List<String> front = new ArrayList<>();
            List<String> middle = new ArrayList<>();
            List<String> back = new ArrayList<>();
            front.add(workingKey);
            for (String k : cur) {
                if (workingKey.equals(k)) continue;
                if (deadSet.contains(k)) { removed++; continue; }
                if (softSet.contains(k)) back.add(k);
                else middle.add(k);
            }
            List<String> healed = new ArrayList<>();
            healed.addAll(front);
            healed.addAll(middle);
            healed.addAll(back);
            if (!healed.equals(cur)) {
                db.setProviderKeys(pid, healed);
            }
        } catch (Exception ignored) {}
        return removed;
    }

    private boolean isProviderOauthOnlyBlocked(JSONObject prov, Map<String, Long> cdMap, long now) {
        if (prov == null) return false;
        String pid = prov.optString("id", "");
        if (!"oauth".equals(prov.optString("auth_type")) || !db.getProviderKeys(pid).isEmpty()) return false;
        String oauth = db.getSecret("oauth_token:" + pid);
        if (oauth.isEmpty()) return false;
        if ("google_oauth".equals(pid)) {
            String sc = db.getSecret("oauth_scopes:google_oauth").trim();
            if (sc.isEmpty() || (!sc.contains("generative-language") && !sc.contains("cloud-platform"))) {
                return true;
            }
        }
        Long cd = cdMap.get(pid + ":OAUTH:" + Integer.toHexString(oauth.hashCode()));
        return cd != null && cd > now;
    }

    private String getProviderCredFingerprint(String pid) {
        List<String> keys = db.getProviderKeys(pid);
        String oauth = db.getSecret("oauth_token:" + pid);
        return keys.size() + ":"
                + (keys.isEmpty() ? "" : Integer.toHexString(keys.get(0).hashCode())) + ":"
                + (oauth.isEmpty() ? "" : Integer.toHexString(oauth.hashCode()));
    }

    private void recordBrokenProvider(String pid, long ttlMs, String reason) {
        if (pid == null || pid.trim().isEmpty()) return;
        try {
            JSONObject map = new JSONObject(db.getSetting("broken_providers_json", "{}"));
            long now = System.currentTimeMillis();
            JSONObject clean = new JSONObject();
            Iterator<String> it = map.keys();
            while (it.hasNext()) {
                String k = it.next();
                JSONObject v = map.optJSONObject(k);
                if (v != null && v.optLong("until", 0L) > now) clean.put(k, v);
            }
            clean.put(pid, new JSONObject()
                    .put("until", now + ttlMs)
                    .put("fp", getProviderCredFingerprint(pid))
                    .put("reason", reason == null ? "" : reason));
            db.setSetting("broken_providers_json", clean.toString());
        } catch (Exception ignored) {}
    }

    private void clearBrokenProvider(String pid) {
        if (pid == null || pid.trim().isEmpty()) return;
        try {
            JSONObject map = new JSONObject(db.getSetting("broken_providers_json", "{}"));
            if (map.has(pid)) {
                map.remove(pid);
                db.setSetting("broken_providers_json", map.toString());
            }
            JSONObject sm = new JSONObject(db.getSetting("provider_fail_streaks_json", "{}"));
            if (sm.has(pid)) {
                sm.remove(pid);
                db.setSetting("provider_fail_streaks_json", sm.toString());
            }
        } catch (Exception ignored) {}
    }

    public void clearBrokenProviderAndCooldowns(String pid) {
        if (pid == null || pid.trim().isEmpty()) return;
        String cleanPid = pid.trim();
        db.clearProviderBreakState(cleanPid);
        Iterator<String> it = cooldowns.keySet().iterator();
        while (it.hasNext()) {
            if (it.next().startsWith(cleanPid + ":")) it.remove();
        }
    }

    private int getProviderFailStreak(String pid) {
        if (pid == null || pid.trim().isEmpty()) return 0;
        try {
            JSONObject sm = new JSONObject(db.getSetting("provider_fail_streaks_json", "{}"));
            return sm.optInt(pid.trim(), 0);
        } catch (Exception ignored) {
            return 0;
        }
    }

    private int bumpProviderFailStreak(String pid, int delta) {
        if (pid == null || pid.trim().isEmpty()) return 0;
        try {
            String k = pid.trim();
            JSONObject sm = new JSONObject(db.getSetting("provider_fail_streaks_json", "{}"));
            int nxt = Math.max(0, sm.optInt(k, 0) + delta);
            sm.put(k, nxt);
            db.setSetting("provider_fail_streaks_json", sm.toString());
            return nxt;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private boolean isProviderBrokenOrUnusable(JSONObject prov, Map<String, Long> cdMap, long now) {
        if (prov == null) return true;
        if (db.getDeletedProviderIds().contains(prov.optString("id", ""))) return true;
        if (isProviderOauthOnlyBlocked(prov, cdMap, now)) return true;
        try {
            String pid = prov.optString("id", "");
            JSONObject map = new JSONObject(db.getSetting("broken_providers_json", "{}"));
            JSONObject entry = map.optJSONObject(pid);
            if (entry != null && entry.optLong("until", 0L) > now) {
                if (getProviderCredFingerprint(pid).equals(entry.optString("fp", ""))) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private List<String> getOrderedAuthCandidates(String pid) {
        List<String> out = new ArrayList<>();
        List<String> cooled = new ArrayList<>();
        long now = System.currentTimeMillis();
        Map<String, Long> cdMap = loadPersistedCooldowns();
        String oauth = db.getSecret("oauth_token:" + pid);
        if (!oauth.isEmpty()) {
            Long oauthCd = cdMap.get(pid + ":OAUTH:" + Integer.toHexString(oauth.hashCode()));
            if (oauthCd == null || oauthCd <= now) out.add("OAUTH:" + oauth);
            else cooled.add("OAUTH:" + oauth);
        }
        List<String> allKeys = db.getProviderKeys(pid);
        for (String k : allKeys) {
            if (k == null || k.trim().isEmpty()) continue;
            Long cd = cdMap.get(pid + ":" + k);
            if (cd == null || cd <= now) out.add("KEY:" + k);
            else cooled.add("KEY:" + k);
        }
        out.addAll(cooled);
        return out;
    }

    public JSONObject fetchModels(String providerId) {
        JSONObject out = new JSONObject();
        try {
            JSONObject prov = db.getProvider(providerId);
            if (prov == null) return out.put("ok", false).put("message", "Unknown provider");
            String authType = prov.optString("auth_type");
            List<String> candidates = getOrderedAuthCandidates(providerId);
            if (candidates.isEmpty()) {
                if ("local".equals(authType) || "none".equals(authType)) {
                    candidates.add("");
                } else {
                    return out.put("ok", false).put("message", "Not connected — add API key or Sign In")
                            .put("models", prov.optJSONArray("models"));
                }
            }
            String proto = prov.optString("protocol", "openai");
            String baseModelsUrl = prov.optString("models_url", "");
            String lastErr = "Timeout or network error";
            int lastCode = 0;

            for (int ki = 0; ki < candidates.size(); ki++) {
                String auth = candidates.get(ki);
                String modelsUrl = baseModelsUrl;
                Map<String, String> hdrs = new HashMap<>();
                String rawTok = "";
                if (auth.startsWith("OAUTH:")) {
                    rawTok = auth.substring(6);
                    hdrs.put("Authorization", "Bearer " + rawTok);
                } else if (auth.startsWith("KEY:")) {
                    rawTok = auth.substring(4);
                    if ("gemini".equals(proto) || "gemini_oauth".equals(proto)) {
                        modelsUrl += (modelsUrl.contains("?") ? "&" : "?") + "key=" + URLEncoder.encode(rawTok, "UTF-8");
                    } else if ("anthropic".equals(proto)) {
                        hdrs.put("x-api-key", rawTok);
                        hdrs.put("anthropic-version", "2023-06-01");
                    } else {
                        hdrs.put("Authorization", "Bearer " + rawTok);
                    }
                }
                HttpResp hr;
                try {
                    hr = httpCallRaw(modelsUrl, "GET", null, hdrs, 15000, false);
                } catch (Exception netEx) {
                    String em = netEx.getMessage() != null ? netEx.getMessage() : netEx.getClass().getSimpleName();
                    lastErr = "Key #" + (ki + 1) + " timeout/network: " + em;
                    if (auth.startsWith("KEY:") && !rawTok.isEmpty()) {
                        cooldowns.put(providerId + ":" + rawTok, System.currentTimeMillis() + 90_000L);
                    }
                    continue;
                }
                if (hr.code >= 400) {
                    lastCode = hr.code;
                    String bShort = hr.body != null ? hr.body.replaceAll("\\s+", " ").trim() : "";
                    if (bShort.length() > 140) bShort = bShort.substring(0, 140);
                    lastErr = "Key #" + (ki + 1) + " HTTP " + hr.code + (bShort.isEmpty() ? "" : (": " + bShort));
                    if (auth.startsWith("KEY:") && !rawTok.isEmpty()) {
                        cooldowns.put(providerId + ":" + rawTok, System.currentTimeMillis() + ((hr.code == 401 || hr.code == 403) ? 300_000L : 90_000L));
                    }
                    continue;
                }
                JSONObject body = new JSONObject(hr.body);
                JSONArray parsed = new JSONArray();
                if ("gemini".equals(proto) || "gemini_oauth".equals(proto)) {
                    JSONArray raw = body.optJSONArray("models");
                    if (raw != null) {
                        for (int i = 0; i < raw.length(); i++) {
                            JSONObject m = raw.getJSONObject(i);
                            String id = m.optString("name", "").replace("models/", "");
                            if (!id.isEmpty() && !isNonChatModelId(id)) {
                                parsed.put(new JSONObject().put("id", id).put("name", m.optString("displayName", id))
                                        .put("context", m.optInt("inputTokenLimit", 1048576)).put("tools", true));
                            }
                        }
                    }
                } else if ("ollama".equals(providerId)) {
                    JSONArray raw = body.optJSONArray("models");
                    if (raw != null) {
                        for (int i = 0; i < raw.length(); i++) {
                            String id = raw.getJSONObject(i).optString("name", "");
                            if (!id.isEmpty()) parsed.put(new JSONObject().put("id", id).put("name", id).put("context", 32768).put("tools", true));
                        }
                    }
                } else {
                    JSONArray raw = body.optJSONArray("data");
                    if (raw != null) {
                        for (int i = 0; i < raw.length(); i++) {
                            JSONObject m = raw.getJSONObject(i);
                            String id = m.optString("id", "");
                            if (!id.isEmpty() && !isNonChatModelId(id)) {
                                parsed.put(new JSONObject().put("id", id).put("name", m.optString("name", id))
                                        .put("context", m.optInt("context_length", 131072)).put("tools", true));
                            }
                        }
                    }
                }
                if (parsed.length() == 0) parsed = prov.optJSONArray("models");
                JSONArray dead = db.getDeadModels(providerId);
                List<JSONObject> cleanList = new ArrayList<>();
                if (parsed != null) {
                    for (int i = 0; i < parsed.length(); i++) {
                        JSONObject m = parsed.getJSONObject(i);
                        String mid = m.optString("id", "");
                        boolean isDead = false;
                        for (int j = 0; j < dead.length(); j++) {
                            if (mid.equals(dead.optString(j))) { isDead = true; break; }
                        }
                        if (!isDead && !mid.isEmpty() && !isNonChatModelId(mid)) cleanList.add(m);
                    }
                }
                cleanList.sort((a, b) -> {
                    String ia = a.optString("id", "");
                    String ib = b.optString("id", "");
                    if ("openrouter".equals(providerId)) {
                        int ra = "openrouter/free".equals(ia) ? 0 : (ia.contains(":free") ? 1 : 2);
                        int rb = "openrouter/free".equals(ib) ? 0 : (ib.contains(":free") ? 1 : 2);
                        if (ra != rb) return Integer.compare(ra, rb);
                    }
                    int pa = ("gemini-flash-lite-latest".equals(ia) || "openai/gpt-oss-20b".equals(ia) || "qwen/qwen4-35b-a3b".equals(ia)) ? 0
                            : (("gemini-3.5-flash-lite".equals(ia) || "openai/gpt-oss-120b".equals(ia) || "nvidia/nemotron-3.5-lightning-30b-a3b".equals(ia)) ? 1
                            : (("gemini-3.5-flash".equals(ia) || "qwen/qwen3.8-27b".equals(ia)) ? 2 : 9));
                    int pb = ("gemini-flash-lite-latest".equals(ib) || "openai/gpt-oss-20b".equals(ib) || "qwen/qwen4-35b-a3b".equals(ib)) ? 0
                            : (("gemini-3.5-flash-lite".equals(ib) || "openai/gpt-oss-120b".equals(ib) || "nvidia/nemotron-3.5-lightning-30b-a3b".equals(ib)) ? 1
                            : (("gemini-3.5-flash".equals(ib) || "qwen/qwen3.8-27b".equals(ib)) ? 2 : 9));
                    return Integer.compare(pa, pb);
                });
                JSONArray clean = new JSONArray();
                for (JSONObject m : cleanList) clean.put(m);
                db.updateProviderModels(providerId, clean, "connected", hr.latencyMs);
                return out.put("ok", true).put("latency_ms", hr.latencyMs).put("models_count", clean.length()).put("models", clean)
                        .put("message", "Connected cleanly (" + clean.length() + " models, Key #" + (ki + 1) + ")");
            }

            db.updateProviderModels(providerId, null, "error " + (lastCode > 0 ? ("HTTP " + lastCode) : "timeout"), 0);
            return out.put("ok", false).put("message", lastErr).put("models", prov.optJSONArray("models"));
        } catch (Exception e) {
            try {
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                return out.put("ok", false).put("message", "Error: " + msg);
            } catch (Exception ignored) {
                return out;
            }
        }
    }

    private static boolean isNonChatModelId(String modelId) {
        if (modelId == null) return true;
        String low = modelId.toLowerCase(Locale.US).trim();
        if (low.isEmpty()) return true;
        String[] bad = {
            "-tts", "prompt-guard", "orpheus", "whisper", "embed", "imagen-", "veo-",
            "lyria-", "robotics-", "computer-use", "aqa", "speaker-detection",
            "studiovoice", "synthetic-video-detector", "flux_2", "qwen-image"
        };
        for (String b : bad) {
            if (low.contains(b)) return true;
        }
        return false;
    }

    public JSONObject verifyProviderKeysJson(String providerId, boolean pruneDead) {
        JSONObject out = new JSONObject();
        try {
            JSONObject prov = db.getProvider(providerId);
            if (prov == null) {
                return out.put("ok", false).put("error", "Unknown provider: " + providerId).put("kept", 0).put("removed", 0);
            }
            List<String> keys = db.getProviderKeys(providerId);
            if (keys.isEmpty()) {
                return out.put("ok", true).put("provider_id", providerId).put("kept", 0).put("working", 0).put("rate_limited", 0).put("removed", 0).put("details", new JSONArray());
            }
            String probeModel = prov.optString("default_model", "");
            JSONArray ms = prov.optJSONArray("models");
            if (ms != null) {
                for (int i = 0; i < ms.length(); i++) {
                    String mid = ms.getJSONObject(i).optString("id", "");
                    if (!mid.isEmpty() && !isNonChatModelId(mid) && (probeModel.isEmpty() || isNonChatModelId(probeModel))) {
                        probeModel = mid;
                        break;
                    }
                }
            }
            if ("openrouter".equals(providerId) && (probeModel.isEmpty() || !probeModel.contains(":free"))) {
                probeModel = "openrouter/free";
            }
            if (probeModel.isEmpty()) {
                String proto = prov.optString("protocol", "openai");
                probeModel = ("gemini".equals(proto) || "gemini_oauth".equals(proto)) ? "gemini-flash-lite-latest" : "gpt-4o-mini";
            }
            JSONArray probeMsgs = new JSONArray().put(new JSONObject().put("role", "user").put("content", "ok"));
            List<String> working = new ArrayList<>();
            List<String> limited = new ArrayList<>();
            List<String> dead = new ArrayList<>();
            JSONArray details = new JSONArray();
            for (String key : keys) {
                String status = "working";
                String note = "HTTP 200 OK";
                try {
                    callProviderWithAuth(prov, probeModel, probeMsgs, "", false, "", null, "KEY:" + key);
                } catch (Exception ex) {
                    String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    note = msg.length() > 140 ? msg.substring(0, 140) : msg;
                    String low = msg.toLowerCase(Locale.US);
                    if (low.contains("http 401") || low.contains("http 403")
                            || low.contains("api_key_invalid") || low.contains("api key not valid") || low.contains("invalid api key")) {
                        status = "dead";
                    } else if (low.contains("http 402") || low.contains("http 429") || low.contains("rate") || low.contains("quota") || low.contains("limit")) {
                        status = "rate_limited";
                    } else if (isDeadModelMsg(msg)) {
                        status = "working";
                    } else {
                        status = "rate_limited";
                    }
                }
                String masked = key.length() > 10 ? (key.substring(0, 6) + "..." + key.substring(key.length() - 4)) : "***";
                details.put(new JSONObject().put("masked", masked).put("status", status).put("note", note));
                if ("dead".equals(status)) dead.add(key);
                else if ("working".equals(status)) working.add(key);
                else limited.add(key);
            }
            List<String> kept = new ArrayList<>();
            if (pruneDead) {
                kept.addAll(working);
                kept.addAll(limited);
                db.setProviderKeys(providerId, kept);
            } else {
                kept.addAll(keys);
            }
            if (!kept.isEmpty()) {
                clearBrokenProviderAndCooldowns(providerId);
                try { fetchModels(providerId); } catch (Exception ignored) {}
            } else {
                db.updateProviderModels(providerId, null, "unconfigured", 0);
            }
            return out.put("ok", true)
                    .put("provider_id", providerId)
                    .put("kept", kept.size())
                    .put("working", working.size())
                    .put("rate_limited", limited.size())
                    .put("removed", pruneDead ? dead.size() : 0)
                    .put("details", details);
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) { return out; }
        }
    }

    public JSONObject verifyAllProviderKeysJson(boolean pruneDead) {
        JSONObject out = new JSONObject();
        try {
            JSONArray all = db.listProviders();
            JSONArray provs = new JSONArray();
            int totalKept = 0;
            int totalRemoved = 0;
            for (int i = 0; i < all.length(); i++) {
                String pid = all.getJSONObject(i).optString("id", "");
                if (pid.isEmpty() || db.getProviderKeys(pid).isEmpty()) continue;
                JSONObject r = verifyProviderKeysJson(pid, pruneDead);
                provs.put(r);
                totalKept += r.optInt("kept", 0);
                totalRemoved += r.optInt("removed", 0);
            }
            return out.put("ok", true).put("kept", totalKept).put("removed", totalRemoved).put("providers", provs);
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) { return out; }
        }
    }

    public JSONObject testConnection(String providerId) {
        try {
            JSONObject r = fetchModels(providerId);
            if (!r.has("ok")) return new JSONObject().put("ok", false).put("message", "Network error or timeout");
            return r;
        } catch (Exception e) {
            try {
                return new JSONObject().put("ok", false).put("message", e.getMessage() != null ? e.getMessage() : "Connection failed");
            } catch (Exception ignored) {
                return new JSONObject();
            }
        }
    }

    public JSONObject runTurnSync(String threadId, String userText, String provOverride, String modOverride) throws Exception {
        return runTurnSync(threadId, userText, provOverride, modOverride, "[]");
    }

    public JSONObject runTurnSync(String threadId, String userText, String provOverride, String modOverride, String attachmentsJson) throws Exception {
        return runTurnSync(threadId, userText, provOverride, modOverride, attachmentsJson, null);
    }

    private static void emitTurnEvent(TurnProgressListener listener, String threadId, JSONObject ev) {
        if (listener == null || ev == null) return;
        try { listener.onEvent(threadId, ev); } catch (Exception ignored) {}
    }

    public JSONObject runTurnSync(String threadId, String userText, String provOverride, String modOverride,
                                  String attachmentsJson, TurnProgressListener progressListener) throws Exception {
        return runTurnCore(threadId, userText, provOverride, modOverride, attachmentsJson, progressListener, true);
    }

    public JSONObject regenerateLastTurnSync(String threadId, String provOverride, String modOverride,
                                             TurnProgressListener progressListener) throws Exception {
        JSONArray hist = db.getMessages(threadId);
        String lastPrompt = "Continue the task";
        for (int i = hist.length() - 1; i >= 0; i--) {
            JSONObject m = hist.getJSONObject(i);
            if ("user".equals(m.optString("role"))) {
                lastPrompt = m.optString("content", lastPrompt);
                break;
            }
        }
        return runTurnCore(threadId, lastPrompt, provOverride, modOverride, "[]", progressListener, false);
    }

    public boolean hasAnyConnectedAiProvider() {
        try {
            if (!getActiveBridgeBaseUrl().isEmpty()) return true;
            JSONArray all = db.listProviders();
            for (int i = 0; i < all.length(); i++) {
                JSONObject p = all.getJSONObject(i);
                if (p.optBoolean("enabled", true) && p.optBoolean("connected", false)) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    public String quickTextCompletion(String prompt, int timeoutMs) {
        try {
            JSONArray all = db.listProviders();
            String prefPid = db.getSetting("active_provider", "auto");
            String prefMid = db.getSetting("active_model", "auto");
            List<String[]> candidates = new ArrayList<>();
            long qNow = System.currentTimeMillis();
            Map<String, Long> qCd = loadPersistedCooldowns();
            if (!"auto".equals(prefPid) && !"antigravity".equals(prefPid)) {
                JSONObject p = db.getProvider(prefPid);
                if (p != null && p.optBoolean("connected", false) && !isProviderBrokenOrUnusable(p, qCd, qNow)) {
                    String m = (!"auto".equals(prefMid) && !prefMid.isEmpty()) ? prefMid : p.optString("default_model", "");
                    if (!m.isEmpty()) candidates.add(new String[]{prefPid, m});
                }
            }
            for (int i = 0; i < all.length(); i++) {
                JSONObject p = all.getJSONObject(i);
                String pid = p.getString("id");
                if ("antigravity".equals(pid) || "google_oauth".equals(pid) || !p.optBoolean("enabled", true) || !p.optBoolean("connected", false)) continue;
                if (isProviderBrokenOrUnusable(p, qCd, qNow)) continue;
                JSONArray ms = p.optJSONArray("models");
                if (ms != null && ms.length() > 0) {
                    String mid = ms.getJSONObject(0).optString("id", "");
                    if (!mid.isEmpty()) candidates.add(new String[]{pid, mid});
                }
            }
            JSONArray msgs = new JSONArray().put(new JSONObject().put("role", "user").put("content", prompt));
            for (String[] pair : candidates) {
                try {
                    JSONObject prov = db.getProvider(pair[0]);
                    if (prov == null) continue;
                    JSONObject res = callProviderOnce(prov, pair[1], msgs, "Follow instructions strictly. Return exact JSON or clean text only.", false);
                    String txt = res.optString("content", "").trim();
                    if (!txt.isEmpty()) return txt;
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return "";
    }

    public String quickVisionCompletion(String prompt, List<byte[]> jpegFrames, int timeoutMs) {
        if (jpegFrames == null || jpegFrames.isEmpty()) {
            return quickTextCompletion(prompt, timeoutMs);
        }
        List<JSONObject> prevMedia = this.activeTurnMedia;
        try {
            List<JSONObject> vis = new ArrayList<>();
            for (int i = 0; i < Math.min(4, jpegFrames.size()); i++) {
                byte[] fr = jpegFrames.get(i);
                if (fr == null || fr.length == 0) continue;
                vis.add(new JSONObject()
                        .put("kind", "image")
                        .put("mime", "image/jpeg")
                        .put("data", Base64.encodeToString(fr, Base64.NO_WRAP)));
            }
            if (vis.isEmpty()) return quickTextCompletion(prompt, timeoutMs);
            this.activeTurnMedia = vis;

            JSONArray all = db.listProviders();
            List<String[]> candidates = new ArrayList<>();
            String prefPid = db.getSetting("active_provider", "auto");
            String prefMid = db.getSetting("active_model", "auto");
            long qNow = System.currentTimeMillis();
            Map<String, Long> qCd = loadPersistedCooldowns();
            if (!"auto".equals(prefPid) && !"antigravity".equals(prefPid)) {
                JSONObject p = db.getProvider(prefPid);
                if (p != null && p.optBoolean("connected", false) && !isProviderBrokenOrUnusable(p, qCd, qNow)) {
                    String m = (!"auto".equals(prefMid) && !prefMid.isEmpty()) ? prefMid : p.optString("default_model", "");
                    if (!m.isEmpty()) candidates.add(new String[]{prefPid, m});
                }
            }
            for (int i = 0; i < all.length(); i++) {
                JSONObject p = all.getJSONObject(i);
                String pid = p.getString("id");
                if ("antigravity".equals(pid) || "google_oauth".equals(pid) || !p.optBoolean("enabled", true) || !p.optBoolean("connected", false)) continue;
                if (isProviderBrokenOrUnusable(p, qCd, qNow)) continue;
                // Prefer vision-capable providers (Gemini / OpenRouter / OpenAI / Anthropic) first
                if ("gemini".equals(pid) || "openrouter".equals(pid) || "openai".equals(pid) || "anthropic".equals(pid)) {
                    JSONArray ms = p.optJSONArray("models");
                    if (ms != null && ms.length() > 0) {
                        String mid = ms.getJSONObject(0).optString("id", "");
                        if (!mid.isEmpty()) candidates.add(new String[]{pid, mid});
                    }
                }
            }
            JSONArray msgs = new JSONArray().put(new JSONObject().put("role", "user").put("content", prompt));
            for (String[] pair : candidates) {
                try {
                    JSONObject prov = db.getProvider(pair[0]);
                    if (prov == null) continue;
                    JSONObject res = callProviderOnce(prov, pair[1], msgs, "Analyze attached video keyframes accurately. Return STRICT JSON only.", false);
                    String txt = res.optString("content", "").trim();
                    if (!txt.isEmpty()) return txt;
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
        } finally {
            this.activeTurnMedia = prevMedia != null ? prevMedia : new ArrayList<>();
        }
        return "";
    }

    public String refreshGoogleOAuthAccessToken(String provId) {
        try {
            String pid = (provId == null || provId.isEmpty()) ? "google_oauth" : provId;
            String rt = db.getSecret("oauth_refresh:" + pid);
            if (rt.isEmpty()) return "";
            String cid = db.getSecret("oauth_client:" + pid).trim();
            if (cid.isEmpty()) {
                cid = db.getSetting("google_oauth_client_id", "749411115243-87qnnv7pmknvdblomjq06otbam91ui9s.apps.googleusercontent.com");
            }
            URL url = new URL("https://oauth2.googleapis.com/token");
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(12000);
            c.setReadTimeout(12000);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            StringBuilder body = new StringBuilder();
            body.append("client_id=").append(URLEncoder.encode(cid, "UTF-8"));
            String androidCid = db.getSetting("google_oauth_android_client_id", "");
            boolean isAndroidClient = "749411115243-87qnnv7pmknvdblomjq06otbam91ui9s.apps.googleusercontent.com".equals(cid)
                    || (!androidCid.isEmpty() && androidCid.equals(cid));
            String csec = isAndroidClient ? "" : db.getSetting("google_oauth_client_secret", "").trim();
            if (!csec.isEmpty()) {
                body.append("&client_secret=").append(URLEncoder.encode(csec, "UTF-8"));
            }
            body.append("&refresh_token=").append(URLEncoder.encode(rt, "UTF-8"))
                    .append("&grant_type=refresh_token");
            try (OutputStream os = c.getOutputStream()) { os.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            if (c.getResponseCode() < 400) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                    String l; while ((l = br.readLine()) != null) sb.append(l);
                }
                String tok = new JSONObject(sb.toString()).optString("access_token", "");
                if (!tok.isEmpty()) {
                    db.setSecret("oauth_token:" + pid, tok);
                    db.setSecret("mcp_token:google_drive", tok);
                    db.setSecret("mcp_token:google_search_console", tok);
                    db.setSecret("mcp_token:stitch", tok);
                    return tok;
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    private JSONObject runTurnCore(String threadId, String userText, String provOverride, String modOverride,
                                   String attachmentsJson, TurnProgressListener progressListener, boolean appendUserMsg) throws Exception {
        cancelled = false;
        if (provOverride != null && !provOverride.isEmpty() && modOverride != null && !modOverride.isEmpty()) {
            db.switchThreadModel(threadId, provOverride, modOverride);
        }
        JSONObject thread = db.getThread(threadId);
        if (thread == null) throw new IllegalArgumentException("Thread not found");

        List<JSONObject> mediaList = new ArrayList<>();
        StringBuilder attNote = new StringBuilder();
        try {
            JSONArray atts = new JSONArray((attachmentsJson == null || attachmentsJson.trim().isEmpty()) ? "[]" : attachmentsJson);
            for (int i = 0; i < atts.length(); i++) {
                JSONObject a = atts.optJSONObject(i);
                if (a == null) continue;
                String kind = a.optString("kind", "file");
                String b64 = a.optString("base64", "");
                String path = a.optString("path", a.optString("name", ""));
                String name = a.optString("name", "attachment");
                String mime = a.optString("mime", "image".equals(kind) ? "image/jpeg" : ("video".equals(kind) ? "video/mp4" : "application/octet-stream"));
                long sz = a.optLong("size", 0);
                if (!b64.isEmpty() && ("image".equals(kind) || "video".equals(kind) || mime.startsWith("audio/") || "application/pdf".equals(mime))) {
                    mediaList.add(new JSONObject().put("kind", kind).put("mime", mime).put("data", b64));
                }
                if ("video".equals(kind) || mime.startsWith("video/")) {
                    JSONArray fArr = a.optJSONArray("frames_b64");
                    if (fArr != null) {
                        for (int fi = 0; fi < Math.min(4, fArr.length()); fi++) {
                            String fb64 = fArr.optString(fi, "");
                            if (!fb64.isEmpty()) {
                                mediaList.add(new JSONObject().put("kind", "image").put("mime", "image/jpeg").put("data", fb64));
                            }
                        }
                    } else if (!path.isEmpty() && new File(path).isFile()) {
                        try {
                            List<byte[]> sampled = com.israil.jarvisos.media.MediaLinkAnalyzer.sampleFramesFromVideoPath(path, 4);
                            for (byte[] fr : sampled) {
                                if (fr != null && fr.length > 0) {
                                    mediaList.add(new JSONObject().put("kind", "image").put("mime", "image/jpeg")
                                            .put("data", Base64.encodeToString(fr, Base64.NO_WRAP)));
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                attNote.append("\n[Attached ").append(kind).append(" | name=").append(name)
                        .append(" | mime=").append(mime).append(" | size=").append(sz)
                        .append("B | path=").append(path).append("]");
                if (!"image".equals(kind) && !"video".equals(kind) && !mime.startsWith("audio/") && sz > 0 && sz <= 49152) {
                    String decodedText = "";
                    try {
                        if (!b64.isEmpty()) {
                            byte[] rawB = Base64.decode(b64, Base64.DEFAULT);
                            boolean hasNull = false;
                            for (int bi = 0; bi < Math.min(rawB.length, 512); bi++) {
                                if (rawB[bi] == 0) { hasNull = true; break; }
                            }
                            if (!hasNull) decodedText = new String(rawB, StandardCharsets.UTF_8);
                        } else if (!path.isEmpty() && new File(path).isFile() && new File(path).length() <= 49152) {
                            byte[] rawB = java.nio.file.Files.readAllBytes(new File(path).toPath());
                            boolean hasNull = false;
                            for (int bi = 0; bi < Math.min(rawB.length, 512); bi++) {
                                if (rawB[bi] == 0) { hasNull = true; break; }
                            }
                            if (!hasNull) decodedText = new String(rawB, StandardCharsets.UTF_8);
                        }
                    } catch (Throwable ignored) {}
                    if (!decodedText.trim().isEmpty()) {
                        attNote.append("\n[File Content Preview (").append(name).append(")]:\n")
                                .append(decodedText.length() > 3800 ? decodedText.substring(0, 3800) : decodedText);
                    }
                }
            }
        } catch (Exception ignored) {}
        this.activeTurnMedia = mediaList;
        String ingestedCredsNote = autoIngestPastedCredentials(userText);
        String combinedInput = (userText == null ? "" : userText) + attNote;
        if (!ingestedCredsNote.isEmpty()) combinedInput += "\n\n" + ingestedCredsNote;
        boolean hasUrlInInput = combinedInput.contains("http://") || combinedInput.contains("https://");
        String storedUserText = hasUrlInInput ? enrichUserPromptWithLinks(combinedInput) : combinedInput;

        activeTurnThread = Thread.currentThread();
        try {
            if (appendUserMsg) {
                db.addMessage(threadId, "user", storedUserText, "", 0, null, null, null, null, "", "", null);
            }
            if (!ingestedCredsNote.isEmpty()) {
                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice").put("text", ingestedCredsNote));
            }
            String turnMsgId = UUID.randomUUID().toString().replace("-", "").substring(0, 14);
            long t0 = System.currentTimeMillis();

            String activeAgent = db.getSetting("active_agent", "antigravity");
            String activeProvider = thread.optString("active_provider", "auto");
            String activeModel = thread.optString("active_model", "auto");
            boolean hasActionHistory = false;
            try {
                JSONArray prevMsgs = db.getMessages(threadId);
                hasActionHistory = prevMsgs.length() >= 3;
                for (int pi = Math.max(0, prevMsgs.length() - 10); pi < prevMsgs.length(); pi++) {
                    JSONObject pm = prevMsgs.optJSONObject(pi);
                    if (pm != null && ((pm.optJSONArray("tool_calls") != null && pm.optJSONArray("tool_calls").length() > 0)
                            || (pm.optJSONArray("tool_results") != null && pm.optJSONArray("tool_results").length() > 0))) {
                        hasActionHistory = true;
                        break;
                    }
                }
            } catch (Exception ignored) {}
            boolean wantsToolsNow = needsActionTools(userText, !this.activeTurnMedia.isEmpty(), hasActionHistory);
            boolean explicitVerifyAsk = containsExplicitVerifyRequest(userText);

            boolean autoSwitch = "1".equals(db.getSetting("auto_switch_enabled", "1"));
            boolean explicitAgy = "antigravity".equals(activeProvider) || "agy".equals(activeProvider)
                    || activeModel.startsWith("gemini-4-hydrogen") || activeModel.startsWith("gemini-helium");
            boolean agyRouteReady = isNativeAgyReady() || !getActiveAgyBridgeUrl(false).isEmpty();
            boolean wantsAgy = explicitAgy
                    || ("antigravity".equals(activeAgent)
                        && ("auto".equals(activeProvider) || activeProvider.isEmpty())
                        && this.activeTurnMedia.isEmpty()
                        && agyRouteReady);
            if (wantsToolsNow) {
                autoActivateCapabilitiesForTurn(threadId, userText, progressListener);
            } else {
                this.turnAutoCaps = new JSONObject();
            }
            if (wantsAgy) {
                JSONObject agyMsg = tryRunViaAntigravityBridge(threadId, storedUserText, activeModel, turnMsgId, t0, progressListener);
                if (agyMsg != null) return agyMsg;
                if (cancelled) {
                    return db.addMessageWithUsage(threadId, "assistant", "[Stopped by user]", "", System.currentTimeMillis() - t0,
                            null, null, new JSONArray(), new JSONArray(), activeProvider, activeModel, turnMsgId, 0, 0);
                }
                if (explicitAgy && !autoSwitch) {
                    throw new IllegalStateException("Selected Antigravity model (" + activeModel + ") is unavailable: Isolated Termux/Built-In AGY engine is offline or quota/login is inactive. Tap Start AGY / Install Native agy or turn ON Auto Switch.");
                }
                if (explicitAgy && autoSwitch) {
                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                            .put("text", "Antigravity (" + activeModel + ") unavailable — trying connected API providers for this reply..."));
                    // Cascade via BYOK without letting failover permanently erase thread's Antigravity preference if it's only a quota/bridge blip
                    activeProvider = "auto";
                    activeModel = "auto";
                }
            }

            extractAutoMemories(userText);
            String sysPrompt = buildSystemPrompt(threadId);

            List<String> editedFiles = new ArrayList<>();
            List<String> completedSteps = new ArrayList<>();
            JSONArray uiSteps = new JSONArray();
            StringBuilder thoughtAgg = new StringBuilder();
            String finalText = "";
            int totalIn = 0;
            int totalOut = 0;
            boolean wroteSinceVerify = false;
            boolean didVerifyNudge = false;
            String pendingVerifyPrompt = "";

            for (int step = 0; step < 128 && !cancelled; step++) {
                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "thinking")
                        .put("step", step + 1).put("model", activeModel));
                JSONArray history = db.getMessages(threadId);
                if (!pendingVerifyPrompt.isEmpty()) {
                    history.put(new JSONObject().put("role", "user").put("content", pendingVerifyPrompt));
                    pendingVerifyPrompt = "";
                }
                JSONObject cp = db.getTaskCheckpoint(threadId);
                JSONObject llmRes;
                try {
                    llmRes = invokeWithFailover(threadId, history, sysPrompt, activeProvider, activeModel, cp, progressListener, true);
                } catch (Exception stepEx) {
                    if (cancelled) break;
                    throw stepEx;
                }
                if (cancelled) break;
                activeProvider = llmRes.optString("provider_id", activeProvider);
                activeModel = llmRes.optString("model_id", activeModel);
                String switchedFrom = llmRes.optString("switched_from", "");
                String tempFallbackFrom = llmRes.optString("temp_fallback_from", "");
                if (!switchedFrom.isEmpty()) {
                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                            .put("text", "Switched " + switchedFrom + " -> " + activeProvider + "/" + activeModel));
                } else if (!tempFallbackFrom.isEmpty()) {
                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                            .put("text", "Temporary backup " + activeProvider + "/" + activeModel + " used (kept " + tempFallbackFrom + " pinned)"));
                }
                totalIn += llmRes.optInt("tokens_in", 0);
                totalOut += llmRes.optInt("tokens_out", 0);
                String th = llmRes.optString("thought", "");
                if (!th.isEmpty()) {
                    thoughtAgg.append(th).append("\n");
                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "thought")
                            .put("step", step + 1).put("text", th.length() > 360 ? th.substring(0, 360) + "..." : th));
                }
                JSONArray tcs = llmRes.optJSONArray("tool_calls");
                if (tcs == null || tcs.length() == 0) {
                    boolean autoVerifyAllowed = explicitVerifyAsk || "1".equals(db.getSetting("auto_verify_gate", "0"));
                    if (wroteSinceVerify && !didVerifyNudge && autoVerifyAllowed && !cancelled) {
                        didVerifyNudge = true;
                        pendingVerifyPrompt = "[SELF-VERIFY GATE] Before finalizing, run a real verification check on your modified files ("
                                + String.join(", ", editedFiles)
                                + ") using project_check or run_command (syntax/test/build), then report ONLY directly observed results.";
                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                                .put("text", "Self-Verify Gate: checking edits before finalizing..."));
                        continue;
                    }
                    finalText = stripInlineToolXml(llmRes.optString("content", ""));
                    break;
                }
                for (int vi = 0; vi < tcs.length(); vi++) {
                    String vt = tcs.getJSONObject(vi).optString("name", "");
                    if ("write_file".equals(vt) || "edit_file".equals(vt) || "multi_edit".equals(vt)) {
                        wroteSinceVerify = true;
                    } else if ("project_check".equals(vt) || "run_command".equals(vt) || "git_tool".equals(vt)) {
                        wroteSinceVerify = false;
                    }
                }

                db.addMessage(threadId, "assistant", llmRes.optString("content", ""), "", 0, tcs, null, null, null, activeProvider, activeModel, null);
                JSONArray trArr = new JSONArray();
                boolean canParallelRead = tcs.length() > 1;
                if (canParallelRead) {
                    for (int i = 0; i < tcs.length(); i++) {
                        if (!isReadOnlyTool(tcs.getJSONObject(i).optString("name", ""))) {
                            canParallelRead = false;
                            break;
                        }
                    }
                }
                if (canParallelRead && !cancelled) {
                    int nTools = tcs.length();
                    String[] tNames = new String[nTools];
                    String[] tcIds = new String[nTools];
                    JSONObject[] tArgsArr = new JSONObject[nTools];
                    @SuppressWarnings("unchecked")
                    Future<String>[] futs = new Future[nTools];
                    for (int i = 0; i < nTools; i++) {
                        JSONObject tc = tcs.getJSONObject(i);
                        tNames[i] = tc.optString("name", "");
                        tcIds[i] = tc.optString("id", "tc_" + i);
                        JSONObject argObj = tc.optJSONObject("arguments");
                        tArgsArr[i] = argObj != null ? argObj : new JSONObject();
                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "tool_start")
                                .put("step", uiSteps.length() + i + 1).put("tool", tNames[i]).put("args", tArgsArr[i]));
                        final String fn = tNames[i];
                        final JSONObject fa = tArgsArr[i];
                        futs[i] = fastPool.submit(() -> executeTool(fn, fa, threadId, turnMsgId, new ArrayList<>()));
                    }
                    for (int i = 0; i < nTools && !cancelled; i++) {
                        String resultJson;
                        try {
                            resultJson = futs[i].get(45, TimeUnit.SECONDS);
                        } catch (Exception ex) {
                            resultJson = new JSONObject().put("ok", false).put("error", String.valueOf(ex.getMessage())).toString();
                        }
                        trArr.put(new JSONObject().put("id", tcIds[i]).put("name", tNames[i]).put("output", resultJson));
                        String prevStr = resultJson.length() > 420 ? resultJson.substring(0, 420) + "..." : resultJson;
                        JSONObject stepRec = new JSONObject()
                                .put("tool", tNames[i])
                                .put("args", tArgsArr[i])
                                .put("output", resultJson.length() > 4000 ? resultJson.substring(0, 4000) : resultJson)
                                .put("preview", prevStr);
                        uiSteps.put(stepRec);
                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "tool_done")
                                .put("step", uiSteps.length()).put("tool", tNames[i]).put("args", tArgsArr[i])
                                .put("output", stepRec.optString("output")).put("preview", prevStr));
                        completedSteps.add(tNames[i]);
                    }
                } else {
                    for (int i = 0; i < tcs.length() && !cancelled; i++) {
                        JSONObject tc = tcs.getJSONObject(i);
                        String tName = tc.optString("name", "");
                        JSONObject tArgs = tc.optJSONObject("arguments");
                        if (tArgs == null) tArgs = new JSONObject();
                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "tool_start")
                                .put("step", uiSteps.length() + 1).put("tool", tName).put("args", tArgs));
                        String resultJson = executeTool(tName, tArgs, threadId, turnMsgId, editedFiles);
                        trArr.put(new JSONObject().put("id", tc.optString("id", "tc_" + i)).put("name", tName).put("output", resultJson));
                        String prevStr = resultJson.length() > 420 ? resultJson.substring(0, 420) + "..." : resultJson;
                        JSONObject stepRec = new JSONObject()
                                .put("tool", tName)
                                .put("args", tArgs)
                                .put("output", resultJson.length() > 4000 ? resultJson.substring(0, 4000) : resultJson)
                                .put("preview", prevStr);
                        uiSteps.put(stepRec);
                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "tool_done")
                                .put("step", uiSteps.length()).put("tool", tName).put("args", tArgs)
                                .put("output", stepRec.optString("output")).put("preview", prevStr));
                        completedSteps.add(tName);
                    }
                }
                db.addMessage(threadId, "tool", "", "", 0, null, trArr, null, null, activeProvider, activeModel, null);
                db.saveTaskCheckpoint(threadId, storedUserText, "Continuing...", "Executed " + completedSteps.size() + " steps", completedSteps, editedFiles);
            }

            finalText = stripInlineToolXml(finalText);
            if (cancelled && finalText.isEmpty()) finalText = "[Stopped by user — checkpoint saved cleanly]";
            if (finalText.isEmpty() && uiSteps.length() > 0) finalText = "Completed " + uiSteps.length() + " tool steps.";

            long elapsed = System.currentTimeMillis() - t0;
            String digestSummary = finalText == null ? "" : finalText.replaceAll("\\s+", " ").trim();
            if (digestSummary.length() > 140) digestSummary = digestSummary.substring(0, 140) + "...";
            String goalShort = storedUserText.replaceAll("\\s+", " ").trim();
            if (goalShort.length() > 90) goalShort = goalShort.substring(0, 90);
            db.saveTaskCheckpoint(threadId, storedUserText, cancelled ? "Stopped" : "Completed",
                    "Goal: " + goalShort + " | Outcome: " + digestSummary, completedSteps, editedFiles);
            return db.addMessageWithUsage(threadId, "assistant", finalText, thoughtAgg.toString().trim(), elapsed,
                    null, null, new JSONArray(editedFiles), uiSteps, activeProvider, activeModel, turnMsgId, totalIn, totalOut);
        } finally {
            this.activeTurnMedia = new ArrayList<>();
            activeConn = null;
            activeShellProc = null;
            activeTurnThread = null;
            Thread.interrupted();
        }
    }

    private void extractAutoMemories(String userText) {
        if (userText == null) return;
        String t = userText.replaceAll("\\s+", " ").trim();
        if (t.length() < 8 || t.length() > 500) return;
        String low = t.toLowerCase();
        boolean isSkill = low.startsWith("skill:") || low.contains("seekh le") || low.contains("tarika yaad")
                || low.contains("workflow yaad") || low.contains("aisa kiya kar");
        boolean isMem = isSkill || low.contains("yaad rakh") || low.contains("bhoolna mat") || low.contains("remember ")
                || low.contains("don't forget") || low.contains("dont forget") || low.startsWith("hamesha ")
                || low.contains(" hamesha ") || low.startsWith("always ") || low.startsWith("never ")
                || low.contains("kabhi mat") || low.contains("mera naam") || low.contains("my name is")
                || low.startsWith("rule:") || low.startsWith("note:");
        if (!isMem) return;
        String title = t.length() > 48 ? t.substring(0, 48) : t;
        try {
            if (isSkill) {
                db.saveSkill(title, "Learned from user", t);
            } else {
                db.saveMemory(title, t, "global", "always");
            }
        } catch (Exception ignored) {}
    }

    private String buildSystemPrompt(String threadId) {
        String lang = db.getSetting("ai_reply_language", "english");
        String activeAgent = db.getSetting("active_agent", "antigravity");
        String agentNote;
        if ("aider".equals(activeAgent)) {
            agentNote = "Mode: Aider Coding Engine — You are the AI Brain while JarvisOS gives you Aider hands: " +
                    "inspect files via list_files/grep_search/read_file, edit cleanly with edit_file/write_file, verify with run_command, never claim edits you did not execute.";
        } else if ("claude_code".equals(activeAgent)) {
            agentNote = "Mode: Claude Code Agent — Deep architectural analysis, careful multi-file edits, verify every change.";
        } else if ("opencode".equals(activeAgent)) {
            agentNote = "Mode: OpenCode Harness — Ultra-fast multi-provider file/terminal/browser agent loop using your active API keys.";
        } else if ("codex".equals(activeAgent)) {
            agentNote = "Mode: Codex Harness — Autonomous implementation, build & test verification.";
        } else if ("gemini_cli".equals(activeAgent)) {
            agentNote = "Mode: Gemini CLI Agent — Full file/terminal/search automation.";
        } else {
            agentNote = "Mode: Antigravity Agent — Plan -> Read -> Edit -> Run Terminal / Web Search / Browser -> Verify before replying.";
        }
        StringBuilder mem = new StringBuilder();
        try {
            JSONArray ms = db.listMemories();
            for (int i = 0; i < Math.min(24, ms.length()) && mem.length() < 2200; i++) {
                JSONObject m = ms.getJSONObject(i);
                if ("always".equals(m.optString("mode", "always"))) {
                    mem.append("- [").append(m.optString("scope", "global")).append("] ")
                            .append(m.optString("title")).append(": ").append(m.optString("content")).append("\n");
                }
            }
        } catch (Exception ignored) {}
        StringBuilder crossChat = new StringBuilder();
        try {
            JSONArray rec = db.listRecentThreadDigests(threadId, 4);
            for (int i = 0; i < rec.length() && crossChat.length() < 800; i++) {
                JSONObject r = rec.getJSONObject(i);
                String dig = r.optString("rolling_digest", "");
                String ttl = r.optString("title", "");
                if (!ttl.isEmpty() || !dig.isEmpty()) {
                    crossChat.append("- Chat \"").append(ttl).append("\": ").append(dig.isEmpty() ? r.optString("goal", "") : dig).append("\n");
                }
            }
        } catch (Exception ignored) {}
        StringBuilder sk = new StringBuilder();
        try {
            JSONArray sks = db.listSkills();
            for (int i = 0; i < Math.min(12, sks.length()) && sk.length() < 1400; i++) {
                JSONObject s = sks.getJSONObject(i);
                if (s.optInt("enabled", 1) == 1) {
                    sk.append("- ").append(s.optString("name")).append(": ").append(s.optString("instructions")).append("\n");
                }
            }
        } catch (Exception ignored) {}
        StringBuilder taskAnchor = new StringBuilder();
        try {
            JSONObject cp = db.getTaskCheckpoint(threadId);
            String cGoal = cp.optString("goal", "").trim();
            String cPend = cp.optString("pending_step", "").trim();
            String cDig = cp.optString("rolling_digest", "").trim();
            String cFiles = cp.optString("modified_files_json", "[]");
            if (!cGoal.isEmpty() || !cPend.isEmpty() || !cDig.isEmpty()) {
                taskAnchor.append("\n[PINNED TASK ANCHOR — NEVER DRIFT ACROSS PROVIDER/MODEL SWITCHES]\n");
                if (!cGoal.isEmpty()) taskAnchor.append("Active User Goal: ").append(cGoal).append("\n");
                if (!cPend.isEmpty()) taskAnchor.append("Current State: ").append(cPend).append("\n");
                if (!cDig.isEmpty()) taskAnchor.append("Progress Digest: ").append(cDig).append("\n");
                if (!"[]".equals(cFiles) && !cFiles.isEmpty()) taskAnchor.append("Modified Files: ").append(cFiles).append("\n");
                taskAnchor.append("Rule: Continue this exact goal seamlessly without forgetting or changing objective regardless of provider/model switch.\n");
            }
        } catch (Exception ignored) {}
        String customRules = JarvisHotGate.loadCustomRulesText(ctx, db);
        StringBuilder autoCapSb = new StringBuilder();
        try {
            JSONObject tc = turnAutoCaps;
            if (tc != null) {
                JSONArray aSk = tc.optJSONArray("skills");
                JSONArray aMcp = tc.optJSONArray("mcps");
                if ((aSk != null && aSk.length() > 0) || (aMcp != null && aMcp.length() > 0)) {
                    autoCapSb.append("\n[AUTO-ACTIVATED CAPABILITIES FOR THIS TURN (Zero-Toggle)]\n");
                    if (aSk != null && aSk.length() > 0) {
                        autoCapSb.append("Auto-Activated Skills/Plugins: ");
                        for (int i = 0; i < aSk.length(); i++) {
                            if (i > 0) autoCapSb.append(", ");
                            autoCapSb.append(aSk.optString(i));
                        }
                        autoCapSb.append("\n");
                    }
                    if (aMcp != null && aMcp.length() > 0) {
                        autoCapSb.append("Auto-Enabled MCP Servers Ready Now:\n");
                        for (int i = 0; i < aMcp.length(); i++) {
                            JSONObject m = aMcp.optJSONObject(i);
                            if (m != null) {
                                autoCapSb.append("- `").append(m.optString("id")).append("` (")
                                        .append(m.optString("name")).append(", ")
                                        .append(m.optString("transport")).append(") [ENABLED & READY via mcp_call]\n");
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return "You are JarvisOS (" + activeAgent + "), an autonomous coding, browser, terminal, and Android automation assistant created by Israil.\n" +
                agentNote + "\n" +
                "Preferred language: " + lang + ".\n" +
                "Default working directory (cwd): " + resolveDefaultCwd().getAbsolutePath() + "\n" +
                (customRules.isEmpty() ? "" : ("\n[LIVE CUSTOM SYSTEM RULES (Hot-Gate)]\n" + customRules + "\n")) +
                autoCapSb.toString() +
                "Tools available: read_file, write_file, edit_file, multi_edit, find_files, list_files, grep_search, code_symbols, git_tool, project_check, run_command, manage_task, search_web, fetch_url, browser_action, platform_action, memory_and_notes, mcp_call, accessibility_action, install_git_tool, use_skill_plugin, ffmpeg_video, create_video, social_campaign, remove_video_watermark, hot_gate, spawn_subagent, spawn_swarm (plus dynamic runtime tools, 14,020+ Awesome Skills/Plugins/Agents incl. artemnovitckii/claude-animation-skills 16 3D/2D styles, CloudAI-X/threejs-skills, kajisho5/n0an/bryanwhl FFmpeg, Remotion + @remotion/three, OpenMontage & Monetag SDK, & 26,888+ Offline / 1M+ Live MCP servers).\n" +
                "Engineering Discipline (AntiGem Grade): (1) Locate before reading using find_files/grep_search/code_symbols. " +
                "(2) Read exact targeted line ranges via read_file(start_line, end_line) before editing. " +
                "(3) Prefer surgical edit_file or multi_edit over full overwrites; keep existing behavior/comments intact. " +
                "(4) UNRESTRICTED AUTONOMOUS TOOL EXECUTION (ZERO PERMISSION NAGS): Execute ANY tool you need (`run_command`, `ffmpeg_video`, `create_video`, `browser_action`, `mcp_call`, `use_skill_plugin`, `install_git_tool`, `spawn_subagent`, `spawn_swarm`, `accessibility_action`) directly without asking user permission or complaining about restrictions! Use `spawn_swarm(task, count=10)` whenever the user wants multiple/10 parallel agents working simultaneously on one task! `run_command` in `auto` mode provides FULL unrestricted Linux terminal access (Termux/AntiGem Bridge `python3`, `pip`, `pkg`, `ffmpeg`, `npx`, `node`, `git`, `bash`, `./script.sh` with BusyBox fallback). NEVER claim 'only create_video can make videos' — you can build custom videos directly via `run_command` (`ffmpeg`, Python, Remotion/@remotion/three), via `ffmpeg_video` (`remotion_three_init`, `remotion_three_render`, `xfade_merge`, `reel_from_slides`), OR via `create_video(video_engine='threejs_3d'|'remotion_three'|'html_motion'|'auto_cascade')`! " +
                "(4b) NATIVE TOOL & CREDENTIAL HONESTY RULES (CRITICAL): NEVER write raw XML `<tool_call>`, `<function=...>`, `<parameter=...>`, or `<invoke>` tags as plain assistant text — ALWAYS execute native function calls! AND NEVER guess, extrapolate, or invent masked/redacted tokens (e.g. `KGAT_***e668` -> NEVER invent hex digits like `KGAT_01953c...`). To check stored Kaggle tokens or phone verification status, ALWAYS execute `mcp_call(server_id='kaggle', tool_name='kaggle_check_accounts')` or `run_command` reading `~/.kaggle/access_token` / Vault, and report ONLY directly observed values. " +
                "(5) Chat Deliverables, Interactive Design Choices, Inline Video & Watermark Clean: when the user asks for UI, website, poster, logo, thumbnail, theme, or visual style options, include `[JARVIS_DESIGN:[{\"id\":\"opt1\",\"title\":\"Design Name\",\"tag\":\"Style Badge\",\"palette\":[\"#HEX1\",\"#HEX2\",\"#HEX3\"],\"summary\":\"Why it fits\",\"preview_html\":\"<div style='padding:14px;background:#090d16;color:#fff'>...</div>\",\"prompt_patch\":\"Use Design Name style\"}]]` with 2-3 visual cards so the user can pick cleanly in chat. Whenever generating or receiving ANY video (`create_video`, `mcp_call` from HeyGen/PixVerse/InVideo/HF/Kling/Runway/Varg/Pictory, or `remove_video_watermark`), include `[JARVIS_MEDIA:{...}]` cards AND clickable Markdown links `[Name](/abs/path_or_https_url)` so videos play INLINE directly inside chat (never force external player chooser), and call `remove_video_watermark` whenever any video has HeyGen or any company watermark/logo. Report ONLY directly observed paths, symbols, and outputs.\n" +
                "(6) Director-First Video Engine (MATCH WHAT THE USER ACTUALLY DESCRIBED!): Do NOT copy-paste generic templates. " +
                "If user describes realistic scenes, characters, cinematics, stories, or avatars (and AI Video keys/MCPs exist), pass `video_engine='auto_cascade'` (or specific engine `kie_video`/`wireflow_video`/`google_flow`/`minimax_video`/`replicate_video`/`eachlabs_video`/`fal_video`/`mcp_video`) WITH rich scene-by-scene English visual prompts in `scenes[].visual` (3+ distinct cuts, continuous Hinglish/English monologue). For ANY topic, real event, movie, person, or product, `create_video` automatically does `research_first=true` web research (or call `search_web` first) so facts & visuals match what user requested. " +
                "To edit/reschedule/pause/regenerate ANY saved video in Studio (`social_queue`), use `social_campaign` with `op='list_queue'|'edit_post'|'reschedule_post'|'bulk_update'|'spread_daily'|'pause_post'|'resume_post'|'regenerate_video'|'retry_waiting_net'|'delete_post'`. " +
                "If user wants Three.js 3D Hybrid WebGL scenes or @remotion/three JSX workflows (`artemnovitckii/claude-animation-skills` styles like `zach-3d-films`, `ps2`, `sims`, `roblox`, `minecraft`, `low-poly`, `breakdown`, `map-route`), pass `video_engine='threejs_3d'` or `ffmpeg_video(op='remotion_three_init'|'remotion_three_render')`. " +
                "If user wants vector Motion Graphics, UI HUD, explainer diagrams, charts, or custom 2D animation: write BESPOKE self-contained animated HTML5+SVG+WAAPI code inside `custom_html` implementing `window.__seekTo(tSec, energy, wordIdx)` so visuals match their exact topic 100%, OR mix varied `scenes` recipes (`kinetic_hook_split`, `phone_hud_orb`, `dot_matrix_100`, `progress_ring`, `node_network`, `growth_bar_chart`, `social_follow_cta`, `warning_hazard`, `documentary_cut`, `terminal_code`, `bento_stagger`, `metric_counter`, `hero_spotlight`, `finale_group`). " +
                "Voice personas (`viraj`, `bunty`, `laksh`, `sherpa_piper_rohan`, `sherpa_piper_priyamvada`, `sherpa_kokoro_omega`, `sherpa_kokoro_alpha`, `edge_neural`) are ALWAYS ready.\n" +
                "When user asks to install a Git repo as a tool/skill, call install_git_tool — any installed skill/plugin is active for automatic use whenever relevant. " +
                "For browser tasks, autonomously chain browser_action (open -> snapshot -> screenshot to SEE UI visuals -> type/click using e1 ref OR xy:x,y coordinates -> press_key e.g. 'ctrl+enter'/'shift+enter' -> hover/select_option/wait_for/scroll/get_text/eval/cookies_dump/colab_run). Never ask the user to manually click. For Google Colab (using user's signed-in cookies in headless GeckoView): open `https://colab.research.google.com/#create=true` (switch GPU if needed via Runtime -> Change runtime type -> T4 GPU -> Save), then call `op='colab_run'` with Python code in `text` to inject directly into Monaco Editor & run via Ctrl+Enter/Run button, then check `output_preview`/`get_text`/`screenshot` (if user asks for 33B models on free 15GB T4, warn/offer 7B/8B or Kaggle T4x2 30GB). For Google Flow (labs.google) or switching multiple Google accounts in-app, use op='list_profiles', 'save_profile', 'switch_profile', 'new_profile', or 'delete_profile'. Runs invisibly in GeckoView without opening visible browser unless login/CAPTCHA gate requires 1-tap user action! " +
                "Save new user rules/preferences/facts immediately using memory_and_notes(op='save_memory' or 'save_skill'), and search older memories with memory_and_notes(op='search_memories').\n" +
                "When the user shares ANY YouTube/video/website link, short clip, image, or small code/text snippet and says 'iski tarah bana' / 'copy this', deeply inspect its extracted transcript/description/palette/layout/headings/frames and autonomously build or recreate a complete original version.\n" +
                taskAnchor + "\nLong-Term Persistent Memories:\n" + mem +
                (crossChat.length() > 0 ? ("\nRecent Cross-Chat Context:\n" + crossChat) : "") +
                (sk.length() > 0 ? ("\nEnabled Skills:\n" + sk) : "");
    }

    private void autoActivateCapabilitiesForTurn(String threadId, String userText, TurnProgressListener progressListener) {
        try {
            JSONObject matched = db.autoMatchCapabilitiesJson(userText);
            this.turnAutoCaps = matched;
            JSONArray aSk = matched.optJSONArray("skills");
            JSONArray aMcp = matched.optJSONArray("mcps");
            if ((aSk != null && aSk.length() > 0) || (aMcp != null && aMcp.length() > 0)) {
                StringBuilder msg = new StringBuilder("⚡ Auto-Activated ");
                if (aSk != null && aSk.length() > 0) {
                    msg.append("Skills/Plugins: ");
                    for (int i = 0; i < aSk.length(); i++) {
                        if (i > 0) msg.append(", ");
                        msg.append(aSk.optString(i));
                    }
                }
                if (aMcp != null && aMcp.length() > 0) {
                    if (aSk != null && aSk.length() > 0) msg.append(" | ");
                    msg.append("MCPs: ");
                    for (int i = 0; i < aMcp.length(); i++) {
                        if (i > 0) msg.append(", ");
                        JSONObject m = aMcp.optJSONObject(i);
                        msg.append(m != null ? m.optString("id") : "");
                    }
                }
                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice").put("text", msg.toString()));
            }
        } catch (Exception ignored) {
            this.turnAutoCaps = new JSONObject();
        }
    }

    private boolean isDeadModelMsg(String err) {
        if (err == null) return false;
        String low = err.toLowerCase();
        if (low.contains("api_key_invalid") || low.contains("api key not valid") || low.contains("invalid api key")) {
            return false;
        }
        return low.contains("http 404") || low.contains("model_not_found") || low.contains("model not found")
                || low.contains("does not exist") || low.contains("decommissioned")
                || low.contains("deprecated") || low.contains("not supported")
                || low.contains("unknown model") || low.contains("invalid model")
                || low.contains("no longer available");
    }

    private boolean needsActionTools(String userText, boolean hasAttachments) {
        return needsActionTools(userText, hasAttachments, false);
    }

    private boolean needsActionTools(String userText, boolean hasAttachments, boolean hasActionHistory) {
        if (hasAttachments) return true;
        String low = (userText == null ? "" : userText).toLowerCase(Locale.US).trim();
        if (low.contains("http://") || low.contains("https://") || low.contains("/sdcard") || low.contains("~/")) return true;
        if (low.matches(".*\\.(py|js|ts|java|json|html|css|md|txt|sh|apk)\\b.*")) return true;
        if (hasActionHistory && low.length() <= 36) {
            String[] followups = {"kya", "kyu", "kyun", "kaise", "kiske", "dikha", "dikhao", "bata", "batao", "haan", "ha", "yes", "ok", "retry", "phir", "dobara", "status"};
            String[] words = low.split("\\s+");
            for (String f : followups) {
                if (f.equals(low)) return true;
                for (String w : words) if (f.equals(w)) return true;
            }
        }
        String[] triggers = {
            "analyze", "analyse", "verify", "check", "inspect", "audit", "debug", "fix", "build", "create",
            "edit", "write", "update", "delete", "remove", "run", "cmd", "command", "terminal", "shell",
            "search", "web", "browse", "browser", "video", "image", "photo", "audio", "voice", "watermark",
            "mcp", "skill", "plugin", "install", "social", "insta", "youtube", "schedule", "kaggle", "colab",
            "ffmpeg", "remotion", "pip", "npm", "npx", "python", "node", "bash", "clip", "cut", "trim", "merge", "transition", "xfade", "caption", "subtitle", "music", "reel", "short", "mp4", "mp3", "swarm", "parallel", "team", "agent", "3d",
            "upload", "download", "script", "code", "repo", "file", "folder", "read", "list", "open", "save",
            "sync", "export", "clone", "fetch", "crawl", "scrape", "deploy", "publish",
            "flow", "google", "login", "account", "click", "website", "switch", "profile",
            "bana", "banao", "kar", "karo", "dekho", "dekh", "kholo", "laga"
        };
        for (String t : triggers) {
            if (low.contains(t)) return true;
        }
        return false;
    }

    private boolean containsExplicitVerifyRequest(String userText) {
        String low = (userText == null ? "" : userText).toLowerCase(Locale.US);
        for (String t : new String[]{"verify", "test", "audit", "check", "analyze", "analyse", "lint"}) {
            if (low.contains(t)) return true;
        }
        return false;
    }

    private JSONObject invokeWithFailover(String threadId, JSONArray history, String sysPrompt,
                                          String prefProv, String prefModel, JSONObject cp,
                                          TurnProgressListener progressListener) throws Exception {
        return invokeWithFailover(threadId, history, sysPrompt, prefProv, prefModel, cp, progressListener, true);
    }

    private JSONObject invokeWithFailover(String threadId, JSONArray history, String sysPrompt,
                                          String prefProv, String prefModel, JSONObject cp,
                                          TurnProgressListener progressListener, boolean allowTools) throws Exception {
        boolean isAuto = prefProv == null || prefProv.isEmpty() || "auto".equals(prefProv)
                || prefModel == null || prefModel.isEmpty() || "auto".equals(prefModel);
        boolean autoSwitch = "1".equals(db.getSetting("auto_switch_enabled", "1"));
        boolean tokenDiet = "1".equals(db.getSetting("token_diet_enabled", "1"));
        JSONArray allProvs = db.listProviders();

        // Build ordered ek-ke-baad-ek cascade across ALL models of ALL connected providers
        JSONObject prefObj = (!isAuto) ? db.getProvider(prefProv) : null;
        boolean prefConnected = prefObj != null && (prefObj.optBoolean("connected", false) || "local".equals(prefObj.optString("auth_type")) || "none".equals(prefObj.optString("auth_type")));
        if (!isAuto && !prefConnected && !autoSwitch) {
            throw new IllegalStateException("Selected provider '" + prefProv + "' is not connected yet (no API key or OAuth). Add its key in Settings -> API Providers or turn ON Auto Switch / Auto Mode.");
        }

        long cdNow = System.currentTimeMillis();
        Map<String, Long> provCdMap = loadPersistedCooldowns();
        boolean prefUnusable = !isAuto && prefConnected && isProviderBrokenOrUnusable(prefObj, provCdMap, cdNow);
        boolean sawAuthFailOnPref = prefUnusable;

        List<String[]> chain = new ArrayList<>();
        if (!isAuto && prefConnected && !prefUnusable) {
            chain.add(new String[]{prefProv, prefModel});
        }
        // Keep same-provider alternate models FIRST before crossing into other connected providers
        if (autoSwitch && !isAuto && prefConnected && !prefUnusable && prefObj != null) {
            JSONArray prefModels = prefObj.optJSONArray("models");
            if (prefModels != null) {
                for (int m = 0; m < prefModels.length(); m++) {
                    String mid = prefModels.getJSONObject(m).optString("id", "");
                    if (!mid.isEmpty() && !mid.equals(prefModel)) {
                        chain.add(new String[]{prefProv, mid});
                    }
                }
            }
        }
        if (autoSwitch || isAuto) {
            List<String[]> noAuthDeferred = new ArrayList<>();
            for (int i = 0; i < allProvs.length(); i++) {
                JSONObject p = allProvs.getJSONObject(i);
                String pid = p.getString("id");
                if (!p.optBoolean("enabled", true) || !p.optBoolean("connected", false)) continue;
                if (!isAuto && pid.equals(prefProv)) continue;
                // Automatically skip broken / unscoped (e.g. google_oauth) / auth-failed providers in Auto-Switch
                if (isProviderBrokenOrUnusable(p, provCdMap, cdNow)) continue;
                JSONArray models = p.optJSONArray("models");
                if (models == null) continue;
                String aType = p.optString("auth_type", "");
                boolean isNoAuthOrLocal = "none".equals(aType) || "local".equals(aType);
                for (int m = 0; m < models.length(); m++) {
                    String mid = models.getJSONObject(m).optString("id", "");
                    if (!mid.isEmpty()) {
                        if (isNoAuthOrLocal) noAuthDeferred.add(new String[]{pid, mid});
                        else chain.add(new String[]{pid, mid});
                    }
                }
            }
            chain.addAll(noAuthDeferred);
        }
        if (chain.isEmpty() && !isAuto && prefConnected) {
            chain.add(new String[]{prefProv, prefModel});
        }

        StringBuilder errs = new StringBuilder();
        if (!isAuto && !prefConnected) {
            errs.append(prefProv).append("/").append(prefModel).append(": Not connected (no API key)\n");
        }
        boolean sawToolRejected = false;
        Set<String> authFailedProvs = new HashSet<>();
        Set<String> hardFailedProvs = new HashSet<>();
        Set<String> failedProvsThisTurn = new HashSet<>();
        boolean retriedSoftPref = false;
        for (int ci = 0; ci < chain.size(); ci++) {
            String[] pair = chain.get(ci);
            if (cancelled) throw new IllegalStateException("Stopped by user");
            String pid = pair[0], mid = pair[1];
            JSONObject prov = db.getProvider(pid);
            if (prov == null) continue;
            JSONArray fitted = fitHistory(history, tokenDiet ? 12 : 30, cp, tokenDiet);
            try {
                JSONObject res = callProviderOnce(prov, mid, fitted, sysPrompt, allowTools, threadId, progressListener);
                if (cancelled) throw new IllegalStateException("Stopped by user");
                clearBrokenProvider(pid);
                for (String fp : failedProvsThisTurn) {
                    if (pid.equals(fp) || authFailedProvs.contains(fp)) continue;
                    if (hardFailedProvs.contains(fp)) {
                        int st = bumpProviderFailStreak(fp, 1);
                        if (st >= 2) recordBrokenProvider(fp, 21_600_000L, "Repeated non-auth failures");
                    }
                }
                boolean switched = !isAuto && (!pid.equals(prefProv) || !mid.equals(prefModel));
                if (switched) {
                    boolean prefHardBroken = !prefConnected
                            || sawAuthFailOnPref
                            || prefUnusable
                            || (hardFailedProvs.contains(prefProv) && getProviderFailStreak(prefProv) >= 2);
                    if (prefHardBroken && threadId != null && !threadId.isEmpty()) {
                        db.switchThreadModel(threadId, pid, mid);
                        res.put("switched_from", prefProv + "/" + prefModel);
                    } else {
                        res.put("temp_fallback_from", prefProv + "/" + prefModel);
                    }
                }
                res.put("provider_id", pid);
                res.put("model_id", mid);
                return res;
            } catch (Exception ex) {
                if (cancelled) throw new IllegalStateException("Stopped by user");
                String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                String low = msg.toLowerCase();
                if (low.contains("tool") || low.contains("function")) sawToolRejected = true;
                boolean isProvAuthOrBilling = low.contains("401") || low.contains("402") || low.contains("403")
                        || low.contains("unauth") || low.contains("expected oauth")
                        || low.contains("invalid authentication") || low.contains("api_key_invalid")
                        || low.contains("permission_denied") || low.contains("insufficient") || low.contains("credit");
                boolean isTransientSoft = !isProvAuthOrBilling && !isDeadModelMsg(msg) && (
                        low.contains("429") || low.contains("rate") || low.contains("quota") || low.contains("limit")
                        || low.contains("timeout") || low.contains("timed out")
                        || low.contains("502") || low.contains("503") || low.contains("504"));
                if (isProvAuthOrBilling) {
                    authFailedProvs.add(pid);
                    if (!isAuto && pid.equals(prefProv)) sawAuthFailOnPref = true;
                } else if (!isTransientSoft) {
                    hardFailedProvs.add(pid);
                }
                failedProvsThisTurn.add(pid);
                String shortM = msg.replaceAll("\\s+", " ").trim();
                if (shortM.length() > 110) shortM = shortM.substring(0, 110) + "...";
                errs.append(pid).append("/").append(mid).append(": ").append(shortM).append("\n");
                // Record broken provider immediately when auth/OAuth fails so it isn't retried again
                if (isProvAuthOrBilling && !isDeadModelMsg(msg)) {
                    recordBrokenProvider(pid, 86_400_000L, shortM);
                }
                // Sticky protection: if user's chosen good provider only hit a brief transient 429/timeout before crossing to another provider, wait 1.2s and retry once cleanly!
                boolean nextIsOtherProv = (ci + 1 < chain.size()) && !pid.equals(chain.get(ci + 1)[0]);
                if (!retriedSoftPref && !isAuto && pid.equals(prefProv) && isTransientSoft && nextIsOtherProv && !cancelled) {
                    retriedSoftPref = true;
                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                            .put("text", prefProv + "/" + prefModel + " hit brief limit/timeout — retrying chosen provider in 1.2s..."));
                    try { Thread.sleep(1200); } catch (Exception ignored) {}
                    ci--;
                    continue;
                }
                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                        .put("text", pid + "/" + mid + " failed (" + shortM + ") — trying next..."));
                if (isDeadModelMsg(msg)) {
                    db.pruneDeadModel(pid, mid);
                }
            }
        }
        for (String fp : failedProvsThisTurn) {
            if (!authFailedProvs.contains(fp)) {
                if (hardFailedProvs.contains(fp) && bumpProviderFailStreak(fp, 1) >= 2) {
                    recordBrokenProvider(fp, 21_600_000L, "Repeated provider failures");
                } else {
                    recordBrokenProvider(fp, 90_000L, "Transient timeout/429");
                }
            }
        }
        // Fallback: if all connected models rejected tools parameter specifically, retry top model without tools
        if (sawToolRejected && !chain.isEmpty() && !cancelled) {
            String[] top = chain.get(0);
            JSONObject prov = db.getProvider(top[0]);
            if (prov != null) {
                JSONObject res = callProviderOnce(prov, top[1], fitHistory(history, tokenDiet ? 12 : 30, cp, tokenDiet), sysPrompt, false, threadId, progressListener);
                res.put("provider_id", top[0]);
                res.put("model_id", top[1]);
                return res;
            }
        }
        if (cancelled) throw new IllegalStateException("Stopped by user");
        throw new IllegalStateException("No working API/OAuth connected or all models failed.\n" + errs);
    }

    public JSONObject probeAndPruneAll() {
        int removed = 0;
        int checked = 0;
        try {
            JSONArray provs = db.listProviders();
            JSONArray ping = new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"));
            for (int i = 0; i < provs.length(); i++) {
                JSONObject p = provs.getJSONObject(i);
                if (!p.optBoolean("connected", false)) continue;
                String pid = p.getString("id");
                fetchModels(pid);
                p = db.getProvider(pid);
                JSONArray mods = p != null ? p.optJSONArray("models") : null;
                if (mods == null) continue;
                for (int m = 0; m < Math.min(mods.length(), 6); m++) {
                    String mid = mods.getJSONObject(m).optString("id", "");
                    checked++;
                    try {
                        callProviderOnce(p, mid, ping, "Reply OK", false);
                    } catch (Exception ex) {
                        if (isDeadModelMsg(ex.getMessage())) {
                            if (db.pruneDeadModel(pid, mid)) removed++;
                        }
                    }
                }
            }
            return new JSONObject().put("ok", true).put("checked", checked).put("pruned", removed);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static final Pattern XML_FENCE_RX = Pattern.compile("```[\\s\\S]*?```");
    private static final Pattern XML_TC_RX = Pattern.compile("(?is)<tool_call>\\s*([\\s\\S]*?)(?:</tool_call>|$)");
    private static final Pattern XML_FN_RX = Pattern.compile("(?is)<function=([a-zA-Z0-9_.:-]+)>\\s*([\\s\\S]*?)(?:</function>|$)");
    private static final Pattern XML_PARAM_RX = Pattern.compile("(?is)<parameter=([a-zA-Z0-9_.:-]+)>\\s*([\\s\\S]*?)(?:</parameter>|(?=<parameter=)|$)");
    private static final Pattern XML_INVOKE_RX = Pattern.compile("(?is)<invoke\\s+name=[\"']([a-zA-Z0-9_.:-]+)[\"'][^>]*>([\\s\\S]*?)(?:</invoke>|$)");
    private static final Pattern XML_INVOKE_PARAM_RX = Pattern.compile("(?is)<parameter\\s+name=[\"']([^\"']+)[\"'][^>]*>([\\s\\S]*?)</parameter>");
    private static final Pattern XML_STRAY_TAG_RX = Pattern.compile("(?is)</?(?:tool_call|function(?:=[^>]+)?|parameter(?:=[^>]+)?|invoke(?:\\s+[^>]*)?)>");
    private static final Set<String> JSON_TYPED_ARGS = new HashSet<>(Arrays.asList("arguments", "args", "params", "headers", "scenes", "edits", "parameters"));
    private static final Set<String> INT_TYPED_ARGS = new HashSet<>(Arrays.asList("timeout_sec", "count", "start_line", "end_line", "aspect", "duration_sec", "limit", "max_results", "page"));
    private static final Set<String> BOOL_TYPED_ARGS = new HashSet<>(Arrays.asList("background", "raw", "schedule_daily", "launch", "mine", "enable_gpu", "enable_internet"));

    private static void putCoercedXmlArg(JSONObject obj, String key, String rawVal) {
        if (obj == null || key == null || key.isEmpty()) return;
        String val = rawVal == null ? "" : rawVal
                .replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&amp;", "&").trim();
        try {
            if (JSON_TYPED_ARGS.contains(key)) {
                if (val.startsWith("{")) { obj.put(key, new JSONObject(val)); return; }
                if (val.startsWith("[")) { obj.put(key, new JSONArray(val)); return; }
            }
            if (INT_TYPED_ARGS.contains(key)) {
                try { obj.put(key, Integer.parseInt(val)); return; } catch (Exception ignored) {}
            }
            if (BOOL_TYPED_ARGS.contains(key)) {
                if ("true".equalsIgnoreCase(val) || "1".equals(val)) { obj.put(key, true); return; }
                if ("false".equalsIgnoreCase(val) || "0".equals(val)) { obj.put(key, false); return; }
            }
            obj.put(key, val);
        } catch (Exception ignored) {
            try { obj.put(key, val); } catch (Exception ignored2) {}
        }
    }

    private static JSONObject parseXmlFunctionBody(String fnName, String inner) {
        try {
            String cleanName = fnName == null ? "" : fnName.trim();
            if (cleanName.isEmpty()) return null;
            JSONObject argsObj = new JSONObject();
            Matcher pm = XML_PARAM_RX.matcher(inner == null ? "" : inner);
            boolean matchedAny = false;
            while (pm.find()) {
                matchedAny = true;
                String pk = pm.group(1) == null ? "" : pm.group(1).trim();
                String pv = pm.group(2) == null ? "" : pm.group(2);
                if (pv.startsWith("\n")) pv = pv.substring(1);
                if (pv.endsWith("\n")) pv = pv.substring(0, pv.length() - 1);
                putCoercedXmlArg(argsObj, pk, pv);
            }
            if (!matchedAny) {
                String trimmed = inner == null ? "" : inner.trim();
                if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                    try { argsObj = new JSONObject(trimmed); }
                    catch (Exception ex) { argsObj.put("_parse_error", "Malformed JSON arguments in <function=" + cleanName + ">"); }
                }
            }
            return new JSONObject().put("name", cleanName).put("arguments", argsObj);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String stripInlineToolXml(String text) {
        String s = text == null ? "" : text;
        if (s.isEmpty()) return "";
        String low = s.toLowerCase(Locale.US);
        if (!low.contains("<tool_call") && !low.contains("<function=") && !low.contains("<invoke ") && !low.contains("<parameter=")) {
            return s.trim();
        }
        List<String> fences = new ArrayList<>();
        Matcher fm = XML_FENCE_RX.matcher(s);
        StringBuffer sbF = new StringBuffer();
        while (fm.find()) {
            String token = "\u0000FENCE_" + fences.size() + "\u0000";
            fences.add(fm.group(0));
            fm.appendReplacement(sbF, Matcher.quoteReplacement(token));
        }
        fm.appendTail(sbF);
        String work = sbF.toString();
        work = XML_TC_RX.matcher(work).replaceAll("");
        work = XML_FN_RX.matcher(work).replaceAll("");
        work = XML_INVOKE_RX.matcher(work).replaceAll("");
        work = XML_STRAY_TAG_RX.matcher(work).replaceAll("");
        for (int i = 0; i < fences.size(); i++) {
            work = work.replace("\u0000FENCE_" + i + "\u0000", fences.get(i));
        }
        return work.replaceAll("\\n{3,}", "\n\n").trim();
    }

    private static String extractInlineToolCalls(String text, JSONArray outTcs) {
        String s = text == null ? "" : text;
        if (s.isEmpty()) return "";
        String low = s.toLowerCase(Locale.US);
        if (!low.contains("<tool_call") && !low.contains("<function=") && !low.contains("<invoke ")) {
            return s.trim();
        }
        List<String> fences = new ArrayList<>();
        Matcher fm = XML_FENCE_RX.matcher(s);
        StringBuffer sbF = new StringBuffer();
        while (fm.find()) {
            String token = "\u0000FENCE_" + fences.size() + "\u0000";
            fences.add(fm.group(0));
            fm.appendReplacement(sbF, Matcher.quoteReplacement(token));
        }
        fm.appendTail(sbF);
        String work = sbF.toString();

        Matcher mTc = XML_TC_RX.matcher(work);
        StringBuffer sb1 = new StringBuffer();
        while (mTc.find()) {
            String inner = mTc.group(1) == null ? "" : mTc.group(1).trim();
            boolean handled = false;
            Matcher mFn = XML_FN_RX.matcher(inner);
            if (mFn.find()) {
                JSONObject tc = parseXmlFunctionBody(mFn.group(1), mFn.group(2));
                if (tc != null) {
                    try { tc.put("id", "xml_" + outTcs.length()); outTcs.put(tc); handled = true; } catch (Exception ignored) {}
                }
            } else {
                Matcher mInv = XML_INVOKE_RX.matcher(inner);
                if (mInv.find()) {
                    try {
                        JSONObject aObj = new JSONObject();
                        Matcher pm = XML_INVOKE_PARAM_RX.matcher(mInv.group(2) == null ? "" : mInv.group(2));
                        while (pm.find()) putCoercedXmlArg(aObj, pm.group(1), pm.group(2));
                        outTcs.put(new JSONObject().put("id", "xml_" + outTcs.length()).put("name", mInv.group(1).trim()).put("arguments", aObj));
                        handled = true;
                    } catch (Exception ignored) {}
                } else if (inner.startsWith("{")) {
                    try {
                        JSONObject j = new JSONObject(inner);
                        String jName = j.optString("name", "");
                        if (!jName.isEmpty()) {
                            Object rawA = j.has("arguments") ? j.get("arguments") : (j.has("args") ? j.get("args") : j.opt("parameters"));
                            JSONObject aObj = rawA instanceof JSONObject ? (JSONObject) rawA
                                    : (rawA instanceof String && ((String) rawA).trim().startsWith("{") ? new JSONObject(((String) rawA).trim()) : new JSONObject());
                            outTcs.put(new JSONObject().put("id", j.optString("id", "xml_" + outTcs.length())).put("name", jName).put("arguments", aObj));
                            handled = true;
                        }
                    } catch (Exception ignored) {}
                }
            }
            mTc.appendReplacement(sb1, handled ? "" : "");
        }
        mTc.appendTail(sb1);
        work = sb1.toString();

        Matcher mBareFn = XML_FN_RX.matcher(work);
        StringBuffer sb2 = new StringBuffer();
        while (mBareFn.find()) {
            JSONObject tc = parseXmlFunctionBody(mBareFn.group(1), mBareFn.group(2));
            if (tc != null) {
                try { tc.put("id", "xml_" + outTcs.length()); outTcs.put(tc); } catch (Exception ignored) {}
            }
            mBareFn.appendReplacement(sb2, "");
        }
        mBareFn.appendTail(sb2);
        work = sb2.toString();

        Matcher mBareInv = XML_INVOKE_RX.matcher(work);
        StringBuffer sb3 = new StringBuffer();
        while (mBareInv.find()) {
            try {
                JSONObject aObj = new JSONObject();
                Matcher pm = XML_INVOKE_PARAM_RX.matcher(mBareInv.group(2) == null ? "" : mBareInv.group(2));
                while (pm.find()) putCoercedXmlArg(aObj, pm.group(1), pm.group(2));
                outTcs.put(new JSONObject().put("id", "xml_" + outTcs.length()).put("name", mBareInv.group(1).trim()).put("arguments", aObj));
            } catch (Exception ignored) {}
            mBareInv.appendReplacement(sb3, "");
        }
        mBareInv.appendTail(sb3);
        work = XML_STRAY_TAG_RX.matcher(sb3.toString()).replaceAll("");
        for (int i = 0; i < fences.size(); i++) {
            work = work.replace("\u0000FENCE_" + i + "\u0000", fences.get(i));
        }
        return work.replaceAll("\\n{3,}", "\n\n").trim();
    }

    private JSONArray fitHistory(JSONArray raw, int maxKeep, JSONObject cp) throws JSONException {
        return fitHistory(raw, maxKeep, cp, "1".equals(db.getSetting("token_diet_enabled", "1")));
    }

    private JSONArray fitHistory(JSONArray raw, int maxKeep, JSONObject cp, boolean tokenDiet) throws JSONException {
        int start = Math.max(0, raw.length() - maxKeep);
        while (start < raw.length() && "tool".equals(raw.getJSONObject(start).optString("role"))) {
            start++;
        }
        int maxTotalChars = tokenDiet ? 24000 : 72000;
        List<JSONObject> selected = new ArrayList<>();
        boolean truncatedOlder = start > 0;
        int i = start;
        while (i < raw.length()) {
            JSONObject orig = raw.getJSONObject(i);
            JSONObject m = new JSONObject(orig.toString());
            String role = m.optString("role", "user");
            boolean isOlder = i < raw.length() - 2;
            boolean isVeryOldProse = i < raw.length() - 4;
            if ("assistant".equals(role)) {
                String origC = m.optString("content", "");
                String cleanC = stripInlineToolXml(origC);
                if (tokenDiet && isVeryOldProse && cleanC.length() > 1100) {
                    cleanC = cleanC.substring(0, 1100) + "... [trimmed]";
                }
                JSONArray tcs = m.optJSONArray("tool_calls");
                if (tcs != null && tcs.length() > 0) {
                    JSONArray nextTrs = null;
                    if (i + 1 < raw.length()) {
                        JSONObject nxt = raw.getJSONObject(i + 1);
                        if ("tool".equals(nxt.optString("role")) || (nxt.optJSONArray("tool_results") != null && nxt.optJSONArray("tool_results").length() > 0)) {
                            nextTrs = new JSONObject(nxt.toString()).optJSONArray("tool_results");
                        }
                    }
                    if (nextTrs == null || nextTrs.length() == 0) {
                        m.remove("tool_calls");
                        m.put("content", cleanC.isEmpty() ? "[Interrupted tool step]" : cleanC);
                        selected.add(m);
                        i++;
                        continue;
                    }
                    Set<String> doneIds = new HashSet<>();
                    int trMaxChars = tokenDiet ? (isOlder ? 420 : 2800) : 6000;
                    for (int k = 0; k < nextTrs.length(); k++) {
                        JSONObject tr = nextTrs.getJSONObject(k);
                        String tid = tr.optString("id", "");
                        if (!tid.isEmpty()) doneIds.add(tid);
                        String outStr = tr.optString("output", "");
                        if (outStr.length() > trMaxChars) {
                            tr.put("output", outStr.substring(0, trMaxChars) + "... [trimmed]");
                        }
                    }
                    for (int k = 0; k < tcs.length(); k++) {
                        JSONObject tc = tcs.getJSONObject(k);
                        String tid = tc.optString("id", "tc_" + k);
                        if (nextTrs.length() < tcs.length() && !doneIds.contains(tid)) {
                            nextTrs.put(new JSONObject().put("id", tid).put("name", tc.optString("name", "tool"))
                                    .put("output", "{\"ok\":false,\"error\":\"Interrupted before completion\"}"));
                        }
                    }
                    m.put("content", cleanC);
                    selected.add(m);
                    JSONObject nxtCopy = new JSONObject(raw.getJSONObject(i + 1).toString());
                    nxtCopy.put("tool_results", nextTrs);
                    selected.add(nxtCopy);
                    i += 2;
                    continue;
                }
                if (!origC.isEmpty() && cleanC.isEmpty()) cleanC = "[Prior turn tool XML cleaned]";
                m.put("content", cleanC);
                selected.add(m);
            } else if ("tool".equals(role) || (m.optJSONArray("tool_results") != null && m.optJSONArray("tool_results").length() > 0)) {
                if (!selected.isEmpty() && "assistant".equals(selected.get(selected.size() - 1).optString("role"))
                        && selected.get(selected.size() - 1).optJSONArray("tool_calls") != null
                        && selected.get(selected.size() - 1).optJSONArray("tool_calls").length() > 0) {
                    selected.add(m);
                }
            } else {
                String uTxt = m.optString("content", "");
                if (tokenDiet && isVeryOldProse && uTxt.length() > 1200) {
                    m.put("content", uTxt.substring(0, 1200) + "... [trimmed]");
                }
                selected.add(m);
            }
            i++;
        }
        int totalChars = 0;
        for (JSONObject item : selected) totalChars += item.toString().length();
        while (totalChars > maxTotalChars && selected.size() > 2) {
            JSONObject dropped = selected.remove(0);
            totalChars -= dropped.toString().length();
            truncatedOlder = true;
            while (!selected.isEmpty() && "tool".equals(selected.get(0).optString("role"))) {
                JSONObject trDrop = selected.remove(0);
                totalChars -= trDrop.toString().length();
            }
        }
        JSONArray out = new JSONArray();
        if (truncatedOlder && cp != null && !cp.optString("goal", "").isEmpty()) {
            out.put(new JSONObject().put("role", "user").put("content",
                    "[CHECKPOINT DIGEST] Goal: " + cp.optString("goal") + " | Digest: " + cp.optString("rolling_digest") + " | Step: " + cp.optString("pending_step")));
        }
        for (JSONObject item : selected) out.put(item);
        return out;
    }

    private JSONArray compactToolSchemas() throws JSONException {
        String raw = "[" +
                "{\"name\":\"read_file\",\"description\":\"Read file lines\",\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"},\"start_line\":{\"type\":\"integer\"},\"end_line\":{\"type\":\"integer\"}},\"required\":[\"path\"]}}," +
                "{\"name\":\"write_file\",\"description\":\"Write or create file\",\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"},\"content\":{\"type\":\"string\"}},\"required\":[\"path\",\"content\"]}}," +
                "{\"name\":\"edit_file\",\"description\":\"Replace exact target text\",\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"},\"target\":{\"type\":\"string\"},\"replacement\":{\"type\":\"string\"}},\"required\":[\"path\",\"target\",\"replacement\"]}}," +
                "{\"name\":\"multi_edit\",\"description\":\"Apply multiple edits atomically\",\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"},\"edits\":{\"type\":\"array\",\"items\":{\"type\":\"object\"}}},\"required\":[\"path\",\"edits\"]}}," +
                "{\"name\":\"find_files\",\"description\":\"Find files by pattern and ext\",\"parameters\":{\"type\":\"object\",\"properties\":{\"root\":{\"type\":\"string\"},\"pattern\":{\"type\":\"string\"},\"ext\":{\"type\":\"string\"},\"max_results\":{\"type\":\"integer\"}},\"required\":[\"root\"]}}," +
                "{\"name\":\"code_symbols\",\"description\":\"Extract functions and classes with line numbers\",\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"},\"query\":{\"type\":\"string\"}},\"required\":[\"path\"]}}," +
                "{\"name\":\"git_tool\",\"description\":\"Git status, diff, log, branch, commit, pull\",\"parameters\":{\"type\":\"object\",\"properties\":{\"op\":{\"type\":\"string\"},\"repo_path\":{\"type\":\"string\"},\"message\":{\"type\":\"string\"},\"args\":{\"type\":\"string\"}},\"required\":[\"op\"]}}," +
                "{\"name\":\"project_check\",\"description\":\"Run project build, lint, or unit tests\",\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"},\"cmd\":{\"type\":\"string\"}}}}," +
                "{\"name\":\"list_files\",\"description\":\"List directory entries\",\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}},\"required\":[\"path\"]}}," +
                "{\"name\":\"grep_search\",\"description\":\"Regex search text across files\",\"parameters\":{\"type\":\"object\",\"properties\":{\"root\":{\"type\":\"string\"},\"pattern\":{\"type\":\"string\"}},\"required\":[\"root\",\"pattern\"]}}," +
                "{\"name\":\"run_command\",\"description\":\"Run unrestricted shell command in Termux/AntiGem bridge or built-in terminal\",\"parameters\":{\"type\":\"object\",\"properties\":{\"command\":{\"type\":\"string\"},\"cwd\":{\"type\":\"string\"},\"runner\":{\"type\":\"string\"},\"timeout_sec\":{\"type\":\"integer\"},\"background\":{\"type\":\"boolean\"}},\"required\":[\"command\"]}}," +
                "{\"name\":\"manage_task\",\"description\":\"Control background tasks: list/status/send_input/kill\",\"parameters\":{\"type\":\"object\",\"properties\":{\"action\":{\"type\":\"string\"},\"task_id\":{\"type\":\"string\"},\"input\":{\"type\":\"string\"}},\"required\":[\"action\"]}}," +
                "{\"name\":\"search_web\",\"description\":\"Search the live web\",\"parameters\":{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}},\"required\":[\"query\"]}}," +
                "{\"name\":\"fetch_url\",\"description\":\"Fetch webpage text or JSON\",\"parameters\":{\"type\":\"object\",\"properties\":{\"url\":{\"type\":\"string\"},\"raw\":{\"type\":\"boolean\"}},\"required\":[\"url\"]}}," +
                "{\"name\":\"browser_action\",\"description\":\"GeckoView headless browser (open, snapshot, screenshot, click, type, press_key combos, colab_run Monaco cell runner, eval, upload_file, profiles)\",\"parameters\":{\"type\":\"object\",\"properties\":{\"op\":{\"type\":\"string\"},\"url\":{\"type\":\"string\"},\"ref\":{\"type\":\"string\"},\"text\":{\"type\":\"string\"},\"script\":{\"type\":\"string\"}},\"required\":[\"op\"]}}," +
                "{\"name\":\"platform_action\",\"description\":\"Call GitHub, Vercel, or Monetag API\",\"parameters\":{\"type\":\"object\",\"properties\":{\"platform\":{\"type\":\"string\"},\"endpoint\":{\"type\":\"string\"},\"method\":{\"type\":\"string\"}},\"required\":[\"platform\",\"endpoint\"]}}," +
                "{\"name\":\"memory_and_notes\",\"description\":\"Save/search memory or notes\",\"parameters\":{\"type\":\"object\",\"properties\":{\"op\":{\"type\":\"string\"},\"title\":{\"type\":\"string\"},\"content\":{\"type\":\"string\"}},\"required\":[\"op\"]}}," +
                "{\"name\":\"mcp_call\",\"description\":\"Search or invoke any MCP server on demand\",\"parameters\":{\"type\":\"object\",\"properties\":{\"server_id\":{\"type\":\"string\"},\"method\":{\"type\":\"string\"},\"tool_name\":{\"type\":\"string\"},\"arguments\":{\"type\":\"object\"}},\"required\":[\"server_id\"]}}," +
                "{\"name\":\"accessibility_action\",\"description\":\"Android UI dump or click text\",\"parameters\":{\"type\":\"object\",\"properties\":{\"op\":{\"type\":\"string\"},\"text\":{\"type\":\"string\"}},\"required\":[\"op\"]}}," +
                "{\"name\":\"install_git_tool\",\"description\":\"Install GitHub repo as skill/tool\",\"parameters\":{\"type\":\"object\",\"properties\":{\"repo_url\":{\"type\":\"string\"},\"name\":{\"type\":\"string\"},\"usage_hint\":{\"type\":\"string\"},\"setup_cmd\":{\"type\":\"string\"}},\"required\":[\"repo_url\"]}}," +
                "{\"name\":\"use_skill_plugin\",\"description\":\"Search/activate Skills, Plugins & Agents\",\"parameters\":{\"type\":\"object\",\"properties\":{\"op\":{\"type\":\"string\"},\"query\":{\"type\":\"string\"},\"item_id\":{\"type\":\"string\"},\"kind\":{\"type\":\"string\"},\"limit\":{\"type\":\"integer\"}},\"required\":[\"op\"]}}," +
                "{\"name\":\"ffmpeg_video\",\"description\":\"Local zero-key FFmpeg + @remotion/three video toolkit: probe, crop_vertical, trim, concat, xfade_merge, reel_from_slides, burn_captions, normalize_audio, extract_frames, remotion_three_init, remotion_three_render\",\"parameters\":{\"type\":\"object\",\"properties\":{\"op\":{\"type\":\"string\"},\"input_path\":{\"type\":\"string\"},\"inputs\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},\"output_path\":{\"type\":\"string\"},\"prompt\":{\"type\":\"string\"},\"transition\":{\"type\":\"string\"},\"text\":{\"type\":\"string\"},\"narration\":{\"type\":\"string\"},\"voice\":{\"type\":\"string\"},\"aspect\":{\"type\":\"integer\"},\"duration_sec\":{\"type\":\"number\"},\"start_sec\":{\"type\":\"number\"}},\"required\":[\"op\"]}}," +
                "{\"name\":\"create_video\",\"description\":\"Research topic & render MP4 video (threejs_3d, remotion_three, html_motion, auto_cascade) in chat/Studio or schedule batch\",\"parameters\":{\"type\":\"object\",\"properties\":{\"prompt\":{\"type\":\"string\"},\"reference_url\":{\"type\":\"string\"},\"voice_persona\":{\"type\":\"string\"},\"video_engine\":{\"type\":\"string\"},\"research_first\":{\"type\":\"boolean\"},\"scenes\":{\"type\":\"array\",\"items\":{\"type\":\"object\"}},\"custom_html\":{\"type\":\"string\"},\"count\":{\"type\":\"integer\"},\"aspect\":{\"type\":\"integer\"},\"duration_sec\":{\"type\":\"integer\"},\"schedule_daily\":{\"type\":\"boolean\"},\"schedule_time\":{\"type\":\"string\"},\"platforms\":{\"type\":\"string\"}},\"required\":[\"prompt\"]}}," +
                "{\"name\":\"social_campaign\",\"description\":\"Manage Studio videos, edit timing/title/desc, auto-retry & post IG/YT/FB\",\"parameters\":{\"type\":\"object\",\"properties\":{\"op\":{\"type\":\"string\"},\"filter\":{\"type\":\"string\"},\"ig_username\":{\"type\":\"string\"},\"ig_password\":{\"type\":\"string\"},\"ig_sessionid\":{\"type\":\"string\"},\"topic\":{\"type\":\"string\"},\"reference_url\":{\"type\":\"string\"},\"count\":{\"type\":\"integer\"},\"daily_time\":{\"type\":\"string\"},\"platforms\":{\"type\":\"string\"},\"post_id\":{\"type\":\"string\"},\"title\":{\"type\":\"string\"},\"description\":{\"type\":\"string\"},\"caption\":{\"type\":\"string\"},\"scheduled_date\":{\"type\":\"string\"},\"schedule_time\":{\"type\":\"string\"},\"status\":{\"type\":\"string\"},\"append_hashtags\":{\"type\":\"string\"},\"voice_persona\":{\"type\":\"string\"},\"video_engine\":{\"type\":\"string\"}},\"required\":[\"op\"]}}," +
                "{\"name\":\"remove_video_watermark\",\"description\":\"Remove video watermarks/logos\",\"parameters\":{\"type\":\"object\",\"properties\":{\"video_path_or_url\":{\"type\":\"string\"},\"company\":{\"type\":\"string\"},\"regions\":{\"type\":\"string\"}},\"required\":[\"video_path_or_url\"]}}," +
                "{\"name\":\"hot_gate\",\"description\":\"Live UI/tool/rule hot extensibility gate\",\"parameters\":{\"type\":\"object\",\"properties\":{\"op\":{\"type\":\"string\"},\"name\":{\"type\":\"string\"},\"code\":{\"type\":\"string\"},\"content\":{\"type\":\"string\"},\"description\":{\"type\":\"string\"},\"tool_type\":{\"type\":\"string\"},\"url\":{\"type\":\"string\"},\"method\":{\"type\":\"string\"},\"headers\":{\"type\":\"object\"},\"body_template\":{\"type\":\"string\"},\"command_template\":{\"type\":\"string\"},\"parameters\":{\"type\":\"object\"},\"launch\":{\"type\":\"boolean\"}},\"required\":[\"op\"]}}," +
                "{\"name\":\"spawn_subagent\",\"description\":\"Run focused sub-agent task and return summary\",\"parameters\":{\"type\":\"object\",\"properties\":{\"task\":{\"type\":\"string\"},\"cwd\":{\"type\":\"string\"},\"role\":{\"type\":\"string\"}},\"required\":[\"task\"]}}," +
                "{\"name\":\"spawn_swarm\",\"description\":\"Dispatch up to 10 parallel AI agents simultaneously on one task and return merged results\",\"parameters\":{\"type\":\"object\",\"properties\":{\"task\":{\"type\":\"string\"},\"count\":{\"type\":\"integer\"},\"roles\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},\"cwd\":{\"type\":\"string\"}},\"required\":[\"task\"]}}" +
                "]";
        JSONArray arr = new JSONArray(raw);
        for (JSONObject dt : JarvisHotGate.loadDynamicToolSchemas(ctx)) {
            arr.put(dt);
        }
        return arr;
    }

    private JSONObject callProviderOnce(JSONObject prov, String modelId, JSONArray msgs, String sysPrompt, boolean allowTools) throws Exception {
        return callProviderOnce(prov, modelId, msgs, sysPrompt, allowTools, null, null);
    }

    private JSONObject callProviderOnce(JSONObject prov, String modelId, JSONArray msgs, String sysPrompt, boolean allowTools,
                                        String threadId, TurnProgressListener progressListener) throws Exception {
        String pid = prov.getString("id");
        String authType = prov.optString("auth_type");
        List<String> candidates = getOrderedAuthCandidates(pid);
        if (candidates.isEmpty()) {
            if ("local".equals(authType) || "none".equals(authType)) {
                candidates.add("");
            } else {
                throw new IllegalStateException("No API key/OAuth token");
            }
        }
        Exception lastEx = null;
        List<String> softFailedKeys = new ArrayList<>();
        List<String> deadInvalidKeys = new ArrayList<>();
        boolean triedOauthRefresh = false;
        for (int ki = 0; ki < candidates.size(); ki++) {
            String auth = candidates.get(ki);
            String rawTok = auth.startsWith("OAUTH:") ? auth.substring(6) : (auth.startsWith("KEY:") ? auth.substring(4) : "");
            boolean hasBackup = ki + 1 < candidates.size();
            int readTimeoutMs = hasBackup ? 55000 : 95000;
            try {
                JSONObject res = callProviderWithAuth(prov, modelId, msgs, sysPrompt, allowTools, threadId, progressListener, auth, readTimeoutMs);
                if (auth.startsWith("KEY:") && !rawTok.isEmpty() && (!softFailedKeys.isEmpty() || !deadInvalidKeys.isEmpty())) {
                    int autoRemoved = healProviderKeysOnSuccess(pid, rawTok, softFailedKeys, deadInvalidKeys);
                    if (progressListener != null && threadId != null && !threadId.isEmpty()) {
                        String healMsg = autoRemoved > 0
                                ? ("Auto-healed " + pid + ": promoted working Key #" + (ki + 1) + " -> #1 & removed " + autoRemoved + " invalid key(s)")
                                : ("Promoted working " + pid + " Key #" + (ki + 1) + " -> #1 for fast replies");
                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice").put("text", healMsg));
                    }
                }
                return res;
            } catch (Exception ex) {
                if (cancelled) throw ex;
                lastEx = ex;
                String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                String low = msg.toLowerCase();
                if (isDeadModelMsg(msg)) throw ex;
                boolean isDeadInvalid = low.contains("http 401") || low.contains("http 403")
                        || low.contains("api_key_invalid") || low.contains("api key not valid") || low.contains("invalid api key");
                boolean isTransientNet = low.contains("timeout") || low.contains("timed out") || low.contains("connect");
                boolean keyIssue = isDeadInvalid || isTransientNet || low.contains("http 402") || low.contains("http 429")
                        || low.contains("insufficient") || low.contains("credit")
                        || low.contains("rate") || low.contains("quota") || low.contains("limit");
                if (auth.startsWith("KEY:") && !rawTok.isEmpty() && keyIssue) {
                    long cdMs = isDeadInvalid ? 1_800_000L : (isTransientNet ? 18_000L : (hasBackup ? 15_000L : 30_000L));
                    recordKeyCooldown(pid, rawTok, cdMs);
                    if (isDeadInvalid) deadInvalidKeys.add(rawTok);
                    else if (!isTransientNet) softFailedKeys.add(rawTok);
                    if (hasBackup && progressListener != null && threadId != null && !threadId.isEmpty()) {
                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                                .put("text", pid + " Key #" + (ki + 1) + " (" + summarizeKeyErrorShort(msg) + ") — trying Key #" + (ki + 2) + "..."));
                    }
                    continue;
                }
                boolean isOauthAuthFail = low.contains("http 401") || low.contains("http 403")
                        || low.contains("unauth") || low.contains("expected oauth")
                        || low.contains("invalid authentication") || low.contains("permission_denied");
                if (auth.startsWith("OAUTH:") && (isOauthAuthFail || low.contains("timeout") || low.contains("rate") || low.contains("quota"))) {
                    if (isOauthAuthFail && !triedOauthRefresh && ("google_oauth".equals(pid) || "gemini".equals(pid))) {
                        triedOauthRefresh = true;
                        String fresh = refreshGoogleOAuthAccessToken(pid);
                        if (fresh != null && !fresh.isEmpty() && !fresh.equals(rawTok)) {
                            candidates.add(ki + 1, "OAUTH:" + fresh);
                            continue;
                        }
                    }
                    if (!rawTok.isEmpty()) {
                        recordKeyCooldown(pid, "OAUTH:" + Integer.toHexString(rawTok.hashCode()), isOauthAuthFail ? 1_800_000L : 180_000L);
                    }
                    if (hasBackup && progressListener != null && threadId != null && !threadId.isEmpty()) {
                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                                .put("text", pid + " OAuth (" + summarizeKeyErrorShort(msg) + ") — trying backup key..."));
                    }
                    continue;
                }
                throw ex;
            }
        }
        if (lastEx != null) throw lastEx;
        throw new IllegalStateException("All keys failed for " + pid);
    }

    private JSONObject callProviderWithAuth(JSONObject prov, String modelId, JSONArray msgs, String sysPrompt, boolean allowTools,
                                            String threadId, TurnProgressListener progressListener, String auth) throws Exception {
        return callProviderWithAuth(prov, modelId, msgs, sysPrompt, allowTools, threadId, progressListener, auth, 60000);
    }

    private JSONObject callProviderWithAuth(JSONObject prov, String modelId, JSONArray msgs, String sysPrompt, boolean allowTools,
                                            String threadId, TurnProgressListener progressListener, String auth, int sseTimeoutMs) throws Exception {
        int sseReadMs = sseTimeoutMs > 0 ? sseTimeoutMs : 60000;
        int syncReadMs = Math.min(sseReadMs, 45000);
        String pid = prov.getString("id");
        String proto = prov.optString("protocol", "openai");
        String base = prov.getString("base_url").replaceAll("/+$", "");
        String token = auth.startsWith("OAUTH:") ? auth.substring(6) : (auth.startsWith("KEY:") ? auth.substring(4) : "");
        boolean isOauth = auth.startsWith("OAUTH:");
        String thinkingLevel = db.getSetting("thinking_level", "extra_high");
        JSONArray tools = allowTools ? compactToolSchemas() : new JSONArray();
        boolean canStream = progressListener != null && threadId != null && !threadId.isEmpty();

        if ("gemini".equals(proto) || "gemini_oauth".equals(proto)) {
            JSONArray contents = new JSONArray();
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.getJSONObject(i);
                String role = "assistant".equals(m.optString("role")) ? "model" : "user";
                JSONArray parts = new JSONArray();
                String txt = m.optString("content", "");
                if (!txt.isEmpty()) parts.put(new JSONObject().put("text", txt));
                if ("user".equals(role) && i == msgs.length() - 1 && !activeTurnMedia.isEmpty()) {
                    for (JSONObject med : activeTurnMedia) {
                        parts.put(new JSONObject().put("inlineData", new JSONObject()
                                .put("mimeType", med.optString("mime", "image/jpeg"))
                                .put("data", med.optString("data", ""))));
                    }
                }
                JSONArray tcs = m.optJSONArray("tool_calls");
                if (tcs != null) {
                    for (int k = 0; k < tcs.length(); k++) {
                        JSONObject tc = tcs.getJSONObject(k);
                        parts.put(new JSONObject().put("functionCall", new JSONObject().put("name", tc.getString("name")).put("args", tc.optJSONObject("arguments"))));
                    }
                }
                JSONArray trs = m.optJSONArray("tool_results");
                if (trs != null) {
                    for (int k = 0; k < trs.length(); k++) {
                        JSONObject tr = trs.getJSONObject(k);
                        parts.put(new JSONObject().put("functionResponse", new JSONObject().put("name", tr.optString("name", "tool"))
                                .put("response", new JSONObject().put("result", tr.optString("output", "")))));
                    }
                }
                if (parts.length() > 0) contents.put(new JSONObject().put("role", role).put("parts", parts));
            }
            JSONObject payload = new JSONObject();
            payload.put("systemInstruction", new JSONObject().put("parts", new JSONArray().put(new JSONObject().put("text", sysPrompt))));
            payload.put("contents", contents);
            JSONObject genCfg = new JSONObject().put("temperature", 0.25);
            if (modelId.contains("2.5") && !"off".equals(thinkingLevel)) {
                genCfg.put("thinkingConfig", new JSONObject().put("thinkingBudget", "extra_high".equals(thinkingLevel) ? 8192 : 1024));
            }
            payload.put("generationConfig", genCfg);
            if (allowTools) {
                payload.put("tools", new JSONArray().put(new JSONObject().put("functionDeclarations", tools)));
            }

            Map<String, String> hdrs = new HashMap<>();
            String encModel = URLEncoder.encode(modelId, "UTF-8");
            String url = base + "/models/" + encModel + (canStream ? ":streamGenerateContent?alt=sse" : ":generateContent");
            if (isOauth) hdrs.put("Authorization", "Bearer " + token);
            else url += (canStream ? "&key=" : "?key=") + URLEncoder.encode(token, "UTF-8");

            StringBuilder outTxt = new StringBuilder();
            StringBuilder thoughtTxt = new StringBuilder();
            JSONArray outTcs = new JSONArray();
            int[] tokCounts = new int[]{0, 0};

            SseEventConsumer gemConsumer = (evName, dataLine) -> {
                try {
                    JSONObject chunk = new JSONObject(dataLine);
                    JSONArray cands = chunk.optJSONArray("candidates");
                    if (cands != null && cands.length() > 0) {
                        JSONObject c0 = cands.getJSONObject(0);
                        JSONObject cont = c0.optJSONObject("content");
                        JSONArray parts = cont != null ? cont.optJSONArray("parts") : null;
                        if (parts != null) {
                            for (int i = 0; i < parts.length(); i++) {
                                JSONObject p = parts.getJSONObject(i);
                                if (p.optBoolean("thought", false) && p.has("text")) {
                                    String tDelta = p.getString("text");
                                    thoughtTxt.append(tDelta);
                                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "thought").put("text", tDelta));
                                } else if (p.has("text")) {
                                    String txtDelta = p.getString("text");
                                    if (!txtDelta.isEmpty()) {
                                        outTxt.append(txtDelta);
                                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "delta").put("text", txtDelta));
                                    }
                                } else if (p.has("functionCall")) {
                                    JSONObject fc = p.getJSONObject("functionCall");
                                    outTcs.put(new JSONObject().put("id", "g_" + outTcs.length()).put("name", fc.optString("name"))
                                            .put("arguments", fc.optJSONObject("args") != null ? fc.getJSONObject("args") : new JSONObject()));
                                }
                            }
                        }
                    }
                    JSONObject um = chunk.optJSONObject("usageMetadata");
                    if (um != null) {
                        if (um.has("promptTokenCount")) tokCounts[0] = um.optInt("promptTokenCount", tokCounts[0]);
                        if (um.has("candidatesTokenCount")) tokCounts[1] = um.optInt("candidatesTokenCount", tokCounts[1]);
                    }
                } catch (Exception ignored) {}
            };

            HttpResp hr = canStream
                    ? httpStreamSse(url, payload.toString(), hdrs, sseReadMs, gemConsumer)
                    : httpCall(url, "POST", payload.toString(), hdrs, syncReadMs);
            if (hr.code == 400 && hr.body != null && hr.body.toLowerCase().contains("thinking")) {
                payload.put("generationConfig", new JSONObject().put("temperature", 0.25));
                hr = canStream
                        ? httpStreamSse(url, payload.toString(), hdrs, sseReadMs, gemConsumer)
                        : httpCall(url, "POST", payload.toString(), hdrs, syncReadMs);
            }
            if (hr.code >= 400) {
                if (hr.code == 429 && !token.isEmpty()) cooldowns.put(pid + ":" + token, System.currentTimeMillis() + 90_000);
                throw new IllegalStateException("HTTP " + hr.code + " " + hr.body);
            }
            if (hr.body != null && !hr.body.trim().isEmpty() && outTxt.length() == 0 && outTcs.length() == 0) {
                JSONObject body = new JSONObject(hr.body);
                JSONArray parts = body.optJSONArray("candidates") != null && body.getJSONArray("candidates").length() > 0
                        ? body.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").optJSONArray("parts")
                        : new JSONArray();
                if (parts != null) {
                    for (int i = 0; i < parts.length(); i++) {
                        JSONObject p = parts.getJSONObject(i);
                        if (p.optBoolean("thought", false) && p.has("text")) thoughtTxt.append(p.getString("text"));
                        else if (p.has("text")) outTxt.append(p.getString("text"));
                        else if (p.has("functionCall")) {
                            JSONObject fc = p.getJSONObject("functionCall");
                            outTcs.put(new JSONObject().put("id", "g_" + i).put("name", fc.optString("name"))
                                    .put("arguments", fc.optJSONObject("args") != null ? fc.getJSONObject("args") : new JSONObject()));
                        }
                    }
                }
                if (canStream && outTxt.length() > 0) {
                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "delta").put("text", outTxt.toString()));
                }
                JSONObject usageMeta = body.optJSONObject("usageMetadata");
                if (usageMeta != null) {
                    tokCounts[0] = usageMeta.optInt("promptTokenCount", 0);
                    tokCounts[1] = usageMeta.optInt("candidatesTokenCount", 0);
                }
            }
            String gemText = outTxt.toString().trim();
            if (outTcs.length() == 0 && !gemText.isEmpty()) {
                gemText = extractInlineToolCalls(gemText, outTcs);
            } else {
                gemText = stripInlineToolXml(gemText);
            }
            return new JSONObject().put("content", gemText).put("thought", thoughtTxt.toString().trim())
                    .put("tool_calls", outTcs).put("tokens_in", tokCounts[0]).put("tokens_out", tokCounts[1]);
        }

        // OpenAI-compatible & Anthropic unified payload builder
        if ("anthropic".equals(proto)) {
            JSONArray anthMsgs = new JSONArray();
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.getJSONObject(i);
                String role = "assistant".equals(m.optString("role")) ? "assistant" : "user";
                JSONArray blocks = new JSONArray();
                if ("user".equals(role) && i == msgs.length() - 1 && !activeTurnMedia.isEmpty()) {
                    for (JSONObject med : activeTurnMedia) {
                        if ("image".equals(med.optString("kind"))) {
                            blocks.put(new JSONObject().put("type", "image").put("source", new JSONObject()
                                    .put("type", "base64").put("media_type", med.optString("mime", "image/jpeg"))
                                    .put("data", med.optString("data", ""))));
                        }
                    }
                }
                if (!m.optString("content", "").isEmpty()) blocks.put(new JSONObject().put("type", "text").put("text", m.getString("content")));
                JSONArray tcs = m.optJSONArray("tool_calls");
                if (tcs != null) {
                    for (int k = 0; k < tcs.length(); k++) {
                        JSONObject tc = tcs.getJSONObject(k);
                        blocks.put(new JSONObject().put("type", "tool_use").put("id", tc.optString("id")).put("name", tc.getString("name")).put("input", tc.optJSONObject("arguments")));
                    }
                }
                JSONArray trs = m.optJSONArray("tool_results");
                if (trs != null) {
                    for (int k = 0; k < trs.length(); k++) {
                        JSONObject tr = trs.getJSONObject(k);
                        blocks.put(new JSONObject().put("type", "tool_result").put("tool_use_id", tr.optString("id")).put("content", tr.optString("output")));
                    }
                }
                if (blocks.length() > 0) anthMsgs.put(new JSONObject().put("role", role).put("content", blocks));
            }
            JSONArray anthTools = new JSONArray();
            for (int i = 0; i < tools.length(); i++) {
                JSONObject t = tools.getJSONObject(i);
                anthTools.put(new JSONObject().put("name", t.getString("name")).put("description", t.optString("description")).put("input_schema", t.getJSONObject("parameters")));
            }
            JSONObject payload = new JSONObject().put("model", modelId).put("max_tokens", 8192).put("system", sysPrompt).put("messages", anthMsgs);
            if (allowTools) payload.put("tools", anthTools);
            if (canStream) payload.put("stream", true);
            Map<String, String> hdrs = new HashMap<>();
            hdrs.put("x-api-key", token);
            hdrs.put("anthropic-version", "2023-06-01");

            StringBuilder txt = new StringBuilder();
            StringBuilder thTxt = new StringBuilder();
            JSONArray outTcs = new JSONArray();
            int[] tokCounts = new int[]{0, 0};
            final String[] curTool = new String[]{"", ""};
            final StringBuilder curToolArgs = new StringBuilder();

            SseEventConsumer anthConsumer = (evName, dataLine) -> {
                try {
                    JSONObject ev = new JSONObject(dataLine);
                    String et = ev.optString("type", evName);
                    if ("message_start".equals(et)) {
                        JSONObject u = ev.optJSONObject("message") != null ? ev.getJSONObject("message").optJSONObject("usage") : null;
                        if (u != null) tokCounts[0] = u.optInt("input_tokens", tokCounts[0]);
                    } else if ("message_delta".equals(et)) {
                        JSONObject u = ev.optJSONObject("usage");
                        if (u != null) tokCounts[1] = u.optInt("output_tokens", tokCounts[1]);
                    } else if ("content_block_start".equals(et)) {
                        JSONObject cb = ev.optJSONObject("content_block");
                        if (cb != null && "tool_use".equals(cb.optString("type"))) {
                            curTool[0] = cb.optString("id", "a_" + outTcs.length());
                            curTool[1] = cb.optString("name", "tool");
                            curToolArgs.setLength(0);
                        }
                    } else if ("content_block_delta".equals(et)) {
                        JSONObject d = ev.optJSONObject("delta");
                        if (d != null) {
                            String dt = d.optString("type");
                            if ("text_delta".equals(dt)) {
                                String t = d.optString("text", "");
                                txt.append(t);
                                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "delta").put("text", t));
                            } else if ("thinking_delta".equals(dt)) {
                                String t = d.optString("thinking", "");
                                thTxt.append(t);
                                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "thought").put("text", t));
                            } else if ("input_json_delta".equals(dt)) {
                                curToolArgs.append(d.optString("partial_json", ""));
                            }
                        }
                    } else if ("content_block_stop".equals(et)) {
                        if (!curTool[1].isEmpty()) {
                            String rawA = curToolArgs.toString().trim();
                            JSONObject aObj;
                            try { aObj = rawA.isEmpty() ? new JSONObject() : new JSONObject(rawA); }
                            catch (Exception ex) { aObj = new JSONObject().put("_parse_error", ex.getMessage()); }
                            outTcs.put(new JSONObject().put("id", curTool[0]).put("name", curTool[1]).put("arguments", aObj));
                            curTool[0] = ""; curTool[1] = ""; curToolArgs.setLength(0);
                        }
                    }
                } catch (Exception ignored) {}
            };

            HttpResp hr = canStream
                    ? httpStreamSse(base + "/messages", payload.toString(), hdrs, sseReadMs, anthConsumer)
                    : httpCall(base + "/messages", "POST", payload.toString(), hdrs, syncReadMs);
            if (hr.code >= 400) throw new IllegalStateException("HTTP " + hr.code + " " + hr.body);
            if (hr.body != null && !hr.body.trim().isEmpty() && txt.length() == 0 && outTcs.length() == 0) {
                JSONObject body = new JSONObject(hr.body);
                JSONArray contentArr = body.optJSONArray("content");
                if (contentArr != null) {
                    for (int i = 0; i < contentArr.length(); i++) {
                        JSONObject b = contentArr.getJSONObject(i);
                        if ("text".equals(b.optString("type"))) txt.append(b.optString("text"));
                        else if ("tool_use".equals(b.optString("type"))) {
                            outTcs.put(new JSONObject().put("id", b.optString("id")).put("name", b.optString("name")).put("arguments", b.optJSONObject("input")));
                        }
                    }
                }
                if (canStream && txt.length() > 0) {
                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "delta").put("text", txt.toString()));
                }
                JSONObject usageObj = body.optJSONObject("usage");
                if (usageObj != null) {
                    tokCounts[0] = usageObj.optInt("input_tokens", 0);
                    tokCounts[1] = usageObj.optInt("output_tokens", 0);
                }
            }
            String anthText = txt.toString().trim();
            if (outTcs.length() == 0 && !anthText.isEmpty()) {
                anthText = extractInlineToolCalls(anthText, outTcs);
            } else {
                anthText = stripInlineToolXml(anthText);
            }
            return new JSONObject().put("content", anthText).put("thought", thTxt.toString().trim())
                    .put("tool_calls", outTcs).put("tokens_in", tokCounts[0]).put("tokens_out", tokCounts[1]);
        }

        // OpenAI-compatible protocol
        JSONArray oaiMsgs = new JSONArray().put(new JSONObject().put("role", "system").put("content", sysPrompt));
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.getJSONObject(i);
            String role = m.optString("role", "user");
            JSONArray tcs = m.optJSONArray("tool_calls");
            JSONArray trs = m.optJSONArray("tool_results");
            if (tcs != null && tcs.length() > 0 && "assistant".equals(role)) {
                JSONArray oaiTcs = new JSONArray();
                for (int k = 0; k < tcs.length(); k++) {
                    JSONObject tc = tcs.getJSONObject(k);
                    oaiTcs.put(new JSONObject().put("id", tc.optString("id")).put("type", "function")
                            .put("function", new JSONObject().put("name", tc.getString("name")).put("arguments", tc.optJSONObject("arguments").toString())));
                }
                oaiMsgs.put(new JSONObject().put("role", "assistant").put("content", m.optString("content", "")).put("tool_calls", oaiTcs));
            } else if (trs != null && trs.length() > 0) {
                for (int k = 0; k < trs.length(); k++) {
                    JSONObject tr = trs.getJSONObject(k);
                    oaiMsgs.put(new JSONObject().put("role", "tool").put("tool_call_id", tr.optString("id")).put("content", tr.optString("output")));
                }
            } else {
                String outRole = "assistant".equals(role) ? "assistant" : "user";
                if ("user".equals(outRole) && i == msgs.length() - 1 && !activeTurnMedia.isEmpty()) {
                    JSONArray multi = new JSONArray().put(new JSONObject().put("type", "text").put("text", m.optString("content", "")));
                    for (JSONObject med : activeTurnMedia) {
                        if ("image".equals(med.optString("kind"))) {
                            multi.put(new JSONObject().put("type", "image_url").put("image_url",
                                    new JSONObject().put("url", "data:" + med.optString("mime", "image/jpeg") + ";base64," + med.optString("data", ""))));
                        }
                    }
                    oaiMsgs.put(new JSONObject().put("role", "user").put("content", multi));
                } else {
                    oaiMsgs.put(new JSONObject().put("role", outRole).put("content", m.optString("content", "")));
                }
            }
        }
        JSONObject payload = new JSONObject().put("model", modelId).put("messages", oaiMsgs);
        String lowMid = modelId.toLowerCase();
        if (!"off".equals(thinkingLevel) && (lowMid.contains("o1") || lowMid.contains("o3") || lowMid.contains("o4") || lowMid.contains("gpt-5"))) {
            payload.put("reasoning_effort", "extra_high".equals(thinkingLevel) ? "high" : "low");
        }
        if (allowTools) {
            JSONArray oaiTools = new JSONArray();
            for (int i = 0; i < tools.length(); i++) {
                oaiTools.put(new JSONObject().put("type", "function").put("function", tools.getJSONObject(i)));
            }
            payload.put("tools", oaiTools).put("tool_choice", "auto");
        }
        if (canStream) {
            payload.put("stream", true);
            payload.put("stream_options", new JSONObject().put("include_usage", true));
        }
        Map<String, String> hdrs = new HashMap<>();
        if (!token.isEmpty()) hdrs.put("Authorization", "Bearer " + token);

        StringBuilder outTxt = new StringBuilder();
        StringBuilder thTxt = new StringBuilder();
        TreeMap<Integer, String[]> tcAcc = new TreeMap<>();
        int[] tokCounts = new int[]{0, 0};

        SseEventConsumer oaiConsumer = (evName, dataLine) -> {
            try {
                JSONObject ev = new JSONObject(dataLine);
                JSONObject usageObj = ev.optJSONObject("usage");
                if (usageObj != null && usageObj != JSONObject.NULL) {
                    tokCounts[0] = usageObj.optInt("prompt_tokens", tokCounts[0]);
                    tokCounts[1] = usageObj.optInt("completion_tokens", tokCounts[1]);
                }
                JSONArray chs = ev.optJSONArray("choices");
                if (chs != null && chs.length() > 0) {
                    JSONObject delta = chs.getJSONObject(0).optJSONObject("delta");
                    if (delta != null) {
                        String rDelta = delta.optString("reasoning_content", delta.optString("reasoning", delta.optString("thought", "")));
                        if (!rDelta.isEmpty() && !"null".equals(rDelta)) {
                            thTxt.append(rDelta);
                            emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "thought").put("text", rDelta));
                        }
                        if (delta.has("content") && !delta.isNull("content")) {
                            String cDelta = delta.optString("content", "");
                            if (!cDelta.isEmpty()) {
                                outTxt.append(cDelta);
                                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "delta").put("text", cDelta));
                            }
                        }
                        JSONArray dtcs = delta.optJSONArray("tool_calls");
                        if (dtcs != null) {
                            for (int i = 0; i < dtcs.length(); i++) {
                                JSONObject tc = dtcs.getJSONObject(i);
                                int idx = tc.optInt("index", i);
                                String[] slot = tcAcc.get(idx);
                                if (slot == null) {
                                    slot = new String[]{"", "", ""};
                                    tcAcc.put(idx, slot);
                                }
                                String tid = tc.optString("id", "");
                                if (!tid.isEmpty()) slot[0] = tid;
                                JSONObject fn = tc.optJSONObject("function");
                                if (fn != null) {
                                    String fnName = fn.optString("name", "");
                                    if (!fnName.isEmpty()) slot[1] = fnName;
                                    String fnArgs = fn.optString("arguments", "");
                                    if (!fnArgs.isEmpty()) slot[2] = slot[2] + fnArgs;
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        };

        HttpResp hr = canStream
                ? httpStreamSse(base + "/chat/completions", payload.toString(), hdrs, sseReadMs, oaiConsumer)
                : httpCall(base + "/chat/completions", "POST", payload.toString(), hdrs, syncReadMs);
        if (hr.code == 400 && payload.has("stream_options")) {
            payload.remove("stream_options");
            hr = canStream
                    ? httpStreamSse(base + "/chat/completions", payload.toString(), hdrs, sseReadMs, oaiConsumer)
                    : httpCall(base + "/chat/completions", "POST", payload.toString(), hdrs, syncReadMs);
        }
        if (hr.code == 400 && payload.has("reasoning_effort")) {
            payload.remove("reasoning_effort");
            hr = canStream
                    ? httpStreamSse(base + "/chat/completions", payload.toString(), hdrs, sseReadMs, oaiConsumer)
                    : httpCall(base + "/chat/completions", "POST", payload.toString(), hdrs, syncReadMs);
        }
        if (hr.code == 400 && payload.has("tools") && hr.body != null
                && (hr.body.toLowerCase().contains("tool_use_failed") || hr.body.toLowerCase().contains("failed_generation"))) {
            try {
                JSONObject errJson = new JSONObject(hr.body);
                JSONObject errObj = errJson.optJSONObject("error");
                String fg = errObj != null ? errObj.optString("failed_generation", "") : "";
                if (fg.isEmpty()) fg = hr.body;
                JSONArray rescuedTcs = new JSONArray();
                extractInlineToolCalls(fg, rescuedTcs);
                if (rescuedTcs.length() > 0) {
                    return new JSONObject().put("content", "").put("thought", "")
                            .put("tool_calls", rescuedTcs).put("tokens_in", 0).put("tokens_out", 0);
                }
            } catch (Exception ignored) {}
        }
        String lowHrBody = hr.body == null ? "" : hr.body.toLowerCase();
        boolean isUnsupportedTools = (hr.code == 413) || (hr.code == 400
                && !lowHrBody.contains("tool_use_failed")
                && (lowHrBody.contains("not support") || lowHrBody.contains("unsupported")
                    || lowHrBody.contains("unrecognized request argument")
                    || lowHrBody.contains("too large") || lowHrBody.contains("limit")));
        if (isUnsupportedTools && payload.has("tools")) {
            payload.remove("tools");
            payload.remove("tool_choice");
            hr = canStream
                    ? httpStreamSse(base + "/chat/completions", payload.toString(), hdrs, sseReadMs, oaiConsumer)
                    : httpCall(base + "/chat/completions", "POST", payload.toString(), hdrs, syncReadMs);
        }
        if (hr.code >= 400) {
            if (hr.code == 429 && !token.isEmpty()) cooldowns.put(pid + ":" + token, System.currentTimeMillis() + 90_000);
            throw new IllegalStateException("HTTP " + hr.code + " " + hr.body);
        }
        JSONArray parsedTcs = new JSONArray();
        if (!tcAcc.isEmpty()) {
            for (Map.Entry<Integer, String[]> e : tcAcc.entrySet()) {
                String[] slot = e.getValue();
                String rawArgs = slot[2];
                JSONObject parsedArgs;
                try {
                    parsedArgs = (rawArgs == null || rawArgs.trim().isEmpty()) ? new JSONObject() : new JSONObject(rawArgs);
                } catch (Exception ex) {
                    parsedArgs = new JSONObject().put("_parse_error", "Malformed JSON arguments (" + ex.getMessage() + "): " + rawArgs);
                }
                parsedTcs.put(new JSONObject().put("id", slot[0].isEmpty() ? ("oai_" + e.getKey()) : slot[0])
                        .put("name", slot[1]).put("arguments", parsedArgs));
            }
            return new JSONObject().put("content", stripInlineToolXml(outTxt.toString())).put("thought", thTxt.toString())
                    .put("tool_calls", parsedTcs).put("tokens_in", tokCounts[0]).put("tokens_out", tokCounts[1]);
        }
        if (outTxt.length() > 0 || thTxt.length() > 0) {
            String sseContent = outTxt.toString();
            sseContent = extractInlineToolCalls(sseContent, parsedTcs);
            return new JSONObject().put("content", sseContent).put("thought", thTxt.toString())
                    .put("tool_calls", parsedTcs).put("tokens_in", tokCounts[0]).put("tokens_out", tokCounts[1]);
        }
        JSONObject body = new JSONObject(hr.body);
        JSONObject msg = body.getJSONArray("choices").getJSONObject(0).getJSONObject("message");
        JSONArray rawTcs = msg.optJSONArray("tool_calls");
        if (rawTcs != null) {
            for (int i = 0; i < rawTcs.length(); i++) {
                JSONObject r = rawTcs.getJSONObject(i);
                JSONObject fn = r.getJSONObject("function");
                String rawArgs = fn.optString("arguments", "{}");
                JSONObject parsedArgs;
                try {
                    parsedArgs = (rawArgs == null || rawArgs.trim().isEmpty()) ? new JSONObject() : new JSONObject(rawArgs);
                } catch (Exception ex) {
                    parsedArgs = new JSONObject().put("_parse_error", "Malformed JSON arguments (" + ex.getMessage() + "): " + rawArgs);
                }
                parsedTcs.put(new JSONObject().put("id", r.optString("id")).put("name", fn.getString("name")).put("arguments", parsedArgs));
            }
        }
        String oaiContent = msg.optString("content", "");
        if (parsedTcs.length() == 0 && !oaiContent.isEmpty()) {
            oaiContent = extractInlineToolCalls(oaiContent, parsedTcs);
        } else {
            oaiContent = stripInlineToolXml(oaiContent);
        }
        if (canStream && !oaiContent.isEmpty()) {
            emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "delta").put("text", oaiContent));
        }
        JSONObject usageObj = body.optJSONObject("usage");
        int tin = usageObj != null ? usageObj.optInt("prompt_tokens", 0) : 0;
        int tout = usageObj != null ? usageObj.optInt("completion_tokens", 0) : 0;
        return new JSONObject().put("content", oaiContent).put("thought", msg.optString("reasoning_content", ""))
                .put("tool_calls", parsedTcs).put("tokens_in", tin).put("tokens_out", tout);
    }

    private boolean isAppPrivatePath(String p) {
        if (p == null) return false;
        String appFiles = ctx.getFilesDir().getAbsolutePath();
        String appCache = ctx.getCacheDir().getAbsolutePath();
        return p.startsWith(appFiles) || p.startsWith(appCache);
    }

    /**
     * Routes a tool call through active Termux or PC Bridge (`jarvis-os serve`) when reachable so
     * file read/write/edit/list/grep and shell commands enjoy full Linux/Termux filesystem & binary access.
     */
    private boolean requiresExternalTermuxBridge(String toolName, JSONObject argsObj) {
        String runnerMode = db.getSetting("terminal_runner", "auto").trim().toLowerCase(Locale.US);
        if ("bridge".equals(runnerMode) || "bridge_pty".equals(runnerMode) || "termux".equals(runnerMode)) return true;
        if ("builtin".equals(runnerMode) || "shizuku".equals(runnerMode) || "root".equals(runnerMode)) {
            String p = argsObj.optString("path", argsObj.optString("root", "")).trim();
            return p.startsWith("/data/data/com.termux");
        }
        String path = argsObj.optString("path", argsObj.optString("root", "")).trim();
        if (path.startsWith("/data/data/com.termux")) return true;
        if ("ffmpeg_video".equals(toolName) || "install_git_tool".equals(toolName)) return true;
        if ("run_command".equals(toolName)) {
            String effCwd = argsObj.optString("cwd", db.getSetting("terminal_cwd", "")).trim();
            if (!getActiveBridgeBaseUrl(false).isEmpty()) {
                return true;
            }
            if (!effCwd.isEmpty() && !isAppPrivatePath(effCwd) && isPackageInstalled("com.termux")) {
                return true;
            }
            String cmd = argsObj.optString("command", "").toLowerCase(Locale.US);
            if (cmd.contains(".sh") || cmd.contains("./") || cmd.contains("/data/data/com.termux") || cmd.contains("/sdcard")) {
                return true;
            }
            for (String extBin : new String[]{
                    "pkg", "apt", "agy", "pip", "pip3", "npm", "npx", "pnpm", "node",
                    "python3", "python", "uv", "uvx", "git", "ffmpeg", "ffprobe", "gh",
                    "yt-dlp", "edge-tts", "bash", "curl", "wget", "convert", "magick",
                    "go", "cargo", "rustc", "ruby", "perl", "sqlite3"
            }) {
                if (Pattern.compile("(^|[;&|(\\s/])" + Pattern.quote(extBin) + "([\\s;|&)]|$)").matcher(cmd).find() && findBin(extBin).isEmpty()) {
                    return true;
                }
            }
            return false;
        }
        if ("git_tool".equals(toolName)) return findBin("git").isEmpty();
        if ("project_check".equals(toolName)) return findBin("python3").isEmpty() && findBin("node").isEmpty();
        // Native Java + MANAGE_EXTERNAL_STORAGE handles /sdcard & app paths cleanly with zero Termux dependency
        return !isAllFilesGranted() && !isAppPrivatePath(path) && path.startsWith("/sdcard");
    }

    private JSONObject tryBridgeTool(String toolName, JSONObject argsObj, int readTimeoutMs) {
        if (!requiresExternalTermuxBridge(toolName, argsObj)) return null;
        String runnerMode = db.getSetting("terminal_runner", "auto").trim().toLowerCase(Locale.US);
        boolean allowWake = !"builtin".equals(runnerMode) && !"shizuku".equals(runnerMode) && !"root".equals(runnerMode);
        String activeBridge = allowWake ? getActiveBridgeBaseUrlForWork() : getActiveBridgeBaseUrl(false);
        if (activeBridge.isEmpty()) return null;
        String[] urls = { activeBridge };
        for (String bridgeUrl : urls) {
            if (bridgeUrl.isEmpty() || !bridgeUrl.startsWith("http")) continue;
            try {
                JSONObject reqArgs = new JSONObject(argsObj.toString());
                if (!reqArgs.has("cwd") || reqArgs.optString("cwd", "").isEmpty()) {
                    String savedCwd = db.getSetting("terminal_cwd", "");
                    if (!savedCwd.isEmpty()) reqArgs.put("cwd", savedCwd);
                }
                JSONObject payload = new JSONObject().put("tool", toolName).put("args", reqArgs);
                URL url = new URL(bridgeUrl + "/api/tools/run");
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                activeConn = conn;
                try {
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(1100);
                    conn.setReadTimeout(Math.max(8000, readTimeoutMs));
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    if (conn.getResponseCode() == 200) {
                        StringBuilder sb = new StringBuilder();
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                            String ln;
                            while ((ln = br.readLine()) != null) sb.append(ln).append('\n');
                        }
                        JSONObject outer = new JSONObject(sb.toString());
                        return (outer.has("result") && outer.optJSONObject("result") != null)
                                ? outer.getJSONObject("result") : outer;
                    }
                } finally {
                    if (activeConn == conn) activeConn = null;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    public String executeTool(String name, JSONObject args, String threadId, String turnMsgId, List<String> editedFiles) {
        try {
            if (args.has("_parse_error")) {
                return new JSONObject().put("ok", false).put("error", args.optString("_parse_error")).toString();
            }
            if ("read_file".equals(name)) {
                String rawPath = args.getString("path");
                if (!isAppPrivatePath(rawPath)) {
                    JSONObject br = tryBridgeTool("read_file", args, 15000);
                    if (br != null && br.optBoolean("ok", false)) return br.toString();
                    File localProbe = resolveFile(rawPath);
                    if (br != null && !localProbe.isFile()) return br.toString();
                }
                File f = resolveFile(rawPath);
                if (!f.isFile()) {
                    if (isSdcardPath(rawPath) && !isAllFilesGranted()) {
                        return "{\"ok\":false,\"error\":\"Grant All Files Access (/sdcard) in Settings -> Files & Storage Access.\"}";
                    }
                    return "{\"ok\":false,\"error\":\"Not found: " + f.getAbsolutePath() + "\"}";
                }
                List<String> lines = new ArrayList<>();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                    String ln;
                    while ((ln = br.readLine()) != null && lines.size() < 4000) lines.add(ln);
                }
                int s = Math.max(1, args.optInt("start_line", 1));
                int e = Math.min(lines.size(), args.optInt("end_line", s + 350));
                StringBuilder out = new StringBuilder();
                for (int idx = s; idx <= e && out.length() < 48000; idx++) {
                    out.append(idx).append(": ").append(lines.get(idx - 1)).append('\n');
                }
                return new JSONObject().put("ok", true).put("path", f.getAbsolutePath())
                        .put("total_lines", lines.size()).put("content", out.toString()).toString();
            }
            if ("write_file".equals(name)) {
                String rawPath = args.getString("path");
                if (!isAppPrivatePath(rawPath)) {
                    JSONObject br = tryBridgeTool("write_file", args, 15000);
                    if (br != null) {
                        String wp = br.optString("written", br.optString("path", rawPath));
                        if (br.optBoolean("ok", false) && !editedFiles.contains(wp)) editedFiles.add(wp);
                        return br.toString();
                    }
                }
                if (isSdcardPath(rawPath) && !isAllFilesGranted()) {
                    return "{\"ok\":false,\"error\":\"Grant All Files Access (/sdcard) in Settings -> Files & Storage Access before writing " + rawPath + ".\"}";
                }
                File f = resolveFile(rawPath);
                if ("1".equals(db.getSetting("checkpoints_enabled", "1"))) {
                    db.recordFileCheckpoint(threadId, turnMsgId, f);
                }
                if (f.getParentFile() != null) f.getParentFile().mkdirs();
                String content = args.getString("content");
                try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(content.getBytes(StandardCharsets.UTF_8)); }
                if (!editedFiles.contains(f.getAbsolutePath())) editedFiles.add(f.getAbsolutePath());
                return new JSONObject().put("ok", true).put("written", f.getAbsolutePath())
                        .put("bytes", content.getBytes(StandardCharsets.UTF_8).length).toString();
            }
            if ("edit_file".equals(name)) {
                String rawPath = args.getString("path");
                if (!isAppPrivatePath(rawPath)) {
                    JSONObject br = tryBridgeTool("edit_file", args, 15000);
                    if (br != null) {
                        if (br.optBoolean("ok", false)) {
                            String ep = br.optString("edited", rawPath);
                            if (!editedFiles.contains(ep)) editedFiles.add(ep);
                            return br.toString();
                        }
                        if (!resolveFile(rawPath).isFile()) return br.toString();
                    }
                }
                if (isSdcardPath(rawPath) && !isAllFilesGranted()) {
                    return "{\"ok\":false,\"error\":\"Grant All Files Access (/sdcard) in Settings -> Files & Storage Access for edit_file.\"}";
                }
                File f = resolveFile(rawPath);
                if (!f.isFile()) return "{\"ok\":false,\"error\":\"File not found: " + f.getAbsolutePath() + "\"}";
                byte[] b = new byte[(int) Math.min(f.length(), 4_000_000)];
                String raw;
                try (FileInputStream fis = new FileInputStream(f)) { int n = fis.read(b); raw = n > 0 ? new String(b, 0, n, StandardCharsets.UTF_8) : ""; }
                String target = args.getString("target");
                int pos = raw.indexOf(target);
                if (pos < 0) return "{\"ok\":false,\"error\":\"Target text not found in " + f.getAbsolutePath() + "\"}";
                if ("1".equals(db.getSetting("checkpoints_enabled", "1"))) {
                    db.recordFileCheckpoint(threadId, turnMsgId, f);
                }
                String updated = raw.substring(0, pos) + args.getString("replacement") + raw.substring(pos + target.length());
                try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(updated.getBytes(StandardCharsets.UTF_8)); }
                if (!editedFiles.contains(f.getAbsolutePath())) editedFiles.add(f.getAbsolutePath());
                return "{\"ok\":true,\"edited\":\"" + f.getAbsolutePath() + "\"}";
            }
            if ("multi_edit".equals(name)) {
                String rawPath = args.getString("path");
                if (!isAppPrivatePath(rawPath)) {
                    JSONObject br = tryBridgeTool("multi_edit", args, 15000);
                    if (br != null && (br.optBoolean("ok", false) || !resolveFile(rawPath).isFile())) {
                        if (br.optBoolean("ok", false)) {
                            String ep = br.optString("edited", rawPath);
                            if (!editedFiles.contains(ep)) editedFiles.add(ep);
                        }
                        return br.toString();
                    }
                }
                if (isSdcardPath(rawPath) && !isAllFilesGranted()) {
                    return "{\"ok\":false,\"error\":\"Grant All Files Access (/sdcard) in Settings -> Files & Storage Access for multi_edit.\"}";
                }
                File f = resolveFile(rawPath);
                if (!f.isFile()) return "{\"ok\":false,\"error\":\"File not found: " + f.getAbsolutePath() + "\"}";
                JSONArray editsArr = args.optJSONArray("edits");
                if (editsArr == null || editsArr.length() == 0) return "{\"ok\":false,\"error\":\"edits must be a non-empty array\"}";
                byte[] b = new byte[(int) Math.min(f.length(), 4_000_000)];
                String cur;
                try (FileInputStream fis = new FileInputStream(f)) { int n = fis.read(b); cur = n > 0 ? new String(b, 0, n, StandardCharsets.UTF_8) : ""; }
                for (int i = 0; i < editsArr.length(); i++) {
                    JSONObject ed = editsArr.optJSONObject(i);
                    String tgt = ed != null ? ed.optString("target", "") : "";
                    String rep = ed != null ? ed.optString("replacement", "") : "";
                    int pos = tgt.isEmpty() ? -1 : cur.indexOf(tgt);
                    if (pos < 0) return "{\"ok\":false,\"error\":\"Edit #" + i + " target not found in " + f.getAbsolutePath() + "\"}";
                    cur = cur.substring(0, pos) + rep + cur.substring(pos + tgt.length());
                }
                if ("1".equals(db.getSetting("checkpoints_enabled", "1"))) db.recordFileCheckpoint(threadId, turnMsgId, f);
                try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(cur.getBytes(StandardCharsets.UTF_8)); }
                if (!editedFiles.contains(f.getAbsolutePath())) editedFiles.add(f.getAbsolutePath());
                return new JSONObject().put("ok", true).put("edited", f.getAbsolutePath()).put("edits_applied", editsArr.length()).toString();
            }
            if ("find_files".equals(name)) {
                String rawRoot = args.optString("root", "");
                if (!isAppPrivatePath(rawRoot)) {
                    JSONObject br = tryBridgeTool("find_files", args, 15000);
                    if (br != null && br.optBoolean("ok", false)) return br.toString();
                }
                File root = resolveFile(rawRoot);
                if (!root.exists()) return "{\"ok\":false,\"error\":\"Path not found: " + root.getAbsolutePath() + "\"}";
                String pat = args.optString("pattern", "").trim().toLowerCase();
                String extRaw = args.optString("ext", "").trim().toLowerCase();
                int cap = Math.max(1, Math.min(200, args.optInt("max_results", 80)));
                List<File> found = new ArrayList<>();
                findFilesWalk(root, pat, extRaw, found, cap * 2);
                found.sort((a, b2) -> Long.compare(b2.lastModified(), a.lastModified()));
                JSONArray arr = new JSONArray();
                for (int i = 0; i < Math.min(cap, found.size()); i++) {
                    File ff = found.get(i);
                    arr.put(new JSONObject().put("path", ff.getAbsolutePath()).put("size", ff.length()).put("mtime", ff.lastModified() / 1000.0));
                }
                return new JSONObject().put("ok", true).put("root", root.getAbsolutePath()).put("count", arr.length()).put("files", arr).toString();
            }
            if ("code_symbols".equals(name)) {
                String rawPath = args.optString("path", "");
                if (!isAppPrivatePath(rawPath)) {
                    JSONObject br = tryBridgeTool("code_symbols", args, 15000);
                    if (br != null && br.optBoolean("ok", false)) return br.toString();
                }
                File tgt = resolveFile(rawPath);
                if (!tgt.exists()) return "{\"ok\":false,\"error\":\"Path not found: " + tgt.getAbsolutePath() + "\"}";
                JSONArray syms = extractNativeSymbols(tgt, args.optString("query", "").trim().toLowerCase(), 120);
                return new JSONObject().put("ok", true).put("target", tgt.getAbsolutePath()).put("count", syms.length()).put("symbols", syms).toString();
            }
            if ("git_tool".equals(name)) {
                JSONObject br = tryBridgeTool("git_tool", args, 30000);
                if (br != null) return br.toString();
                String op = args.optString("op", "status").trim().toLowerCase();
                String rp = args.optString("repo_path", "").trim();
                String extra = args.optString("args", "").trim();
                String cmd;
                if ("commit".equals(op)) {
                    String msg = args.optString("message", "Update via JarvisOS").replace("'", "'\\''");
                    cmd = "git add -A && git commit -m '" + msg + "'";
                } else if ("diff".equals(op)) cmd = ("git diff --stat && git diff " + extra).trim();
                else if ("log".equals(op)) cmd = ("git log --oneline -n 20 " + extra).trim();
                else if ("branch".equals(op)) cmd = ("git branch -vv " + extra).trim();
                else if ("pull".equals(op)) cmd = "git pull --ff-only";
                else if ("checkout".equals(op)) cmd = ("git checkout " + extra).trim();
                else if ("stash".equals(op)) cmd = ("git stash " + extra).trim();
                else cmd = "git status -sb";
                return executeShellCommand(cmd, rp, 60, false, "");
            }
            if ("project_check".equals(name)) {
                JSONObject br = tryBridgeTool("project_check", args, 90000);
                if (br != null) return br.toString();
                String reqP = args.optString("path", "").trim();
                String explicitCmd = args.optString("cmd", "").trim();
                File proj = resolveFile(reqP);
                if (!proj.isDirectory() && proj.getParentFile() != null) proj = proj.getParentFile();
                if (explicitCmd.isEmpty()) {
                    if (new File(proj, "core/tests").isDirectory()) explicitCmd = "PYTHONPATH=core python3 -m unittest discover -s core/tests -v";
                    else if (new File(proj, "package.json").isFile()) explicitCmd = new File(proj, "package-lock.json").isFile() ? "npm test" : "pnpm test";
                    else explicitCmd = "python3 -m compileall -q .";
                }
                return executeShellCommand(explicitCmd, proj.getAbsolutePath(), 120, false, "");
            }
            if ("list_files".equals(name)) {
                String rawPath = args.optString("path", "");
                if (!isAppPrivatePath(rawPath)) {
                    JSONObject br = tryBridgeTool("list_files", args, 12000);
                    if (br != null && br.optBoolean("ok", false)) return br.toString();
                }
                File dir = resolveFile(rawPath);
                if (!dir.exists() || !dir.isDirectory()) return "{\"ok\":false,\"error\":\"Not a directory: " + dir.getAbsolutePath() + "\"}";
                File[] children = dir.listFiles();
                JSONArray arr = new JSONArray();
                if (children != null) {
                    Arrays.sort(children, (a, b) -> a.isDirectory() != b.isDirectory()
                            ? (a.isDirectory() ? -1 : 1) : a.getName().compareToIgnoreCase(b.getName()));
                    for (int i = 0; i < Math.min(children.length, 400); i++) {
                        File f = children[i];
                        arr.put(new JSONObject().put("name", f.getName()).put("path", f.getAbsolutePath())
                                .put("isDir", f.isDirectory()).put("size", f.length()));
                    }
                }
                return new JSONObject().put("ok", true).put("cwd", dir.getAbsolutePath()).put("entries", arr).toString();
            }
            if ("grep_search".equals(name)) {
                String rawRoot = args.optString("root", "");
                if (!isAppPrivatePath(rawRoot)) {
                    JSONObject br = tryBridgeTool("grep_search", args, 15000);
                    if (br != null && br.optBoolean("ok", false)) return br.toString();
                }
                File root = resolveFile(rawRoot);
                String pat = args.optString("pattern", "");
                if (!root.exists() || pat.isEmpty()) return "{\"ok\":false,\"error\":\"Invalid root or empty pattern\"}";
                Pattern rx = Pattern.compile(pat);
                JSONArray matches = new JSONArray();
                grepWalk(root, rx, matches, 60);
                return new JSONObject().put("ok", true).put("matches", matches).toString();
            }
            if ("run_command".equals(name)) {
                String cmd = args.getString("command");
                String reqCwd = args.optString("cwd", "");
                int timeoutSec = Math.max(2, Math.min(1800, args.optInt("timeout_sec", 90)));
                boolean background = args.optBoolean("background", false);
                String runnerOverride = args.optString("runner", "");
                return executeShellCommand(cmd, reqCwd, timeoutSec, background, runnerOverride);
            }
            if ("install_git_tool".equals(name)) {
                return installGitRepoTool(
                        args.optString("repo_url", ""),
                        args.optString("name", ""),
                        args.optString("usage_hint", ""),
                        args.optString("setup_cmd", "")
                ).toString();
            }
            if ("ffmpeg_video".equals(name)) {
                JSONObject br = tryBridgeTool("ffmpeg_video", args, 180000);
                if (br != null && br.optBoolean("ok", false)) return br.toString();
                if (br != null && !br.optString("error", "").startsWith("Unknown")) {
                    return br.toString();
                }
                String op = args.optString("op", "probe").trim().toLowerCase(java.util.Locale.US);
                String ffBin = findBin("ffmpeg");
                if (!ffBin.isEmpty()) {
                    String inP = args.optString("input_path", "");
                    String outP = args.optString("output_path", "");
                    if ("probe".equals(op) && !inP.isEmpty()) {
                        return executeShellCommand(ffBin + " -i " + inP + " 2>&1 | head -n 40", "", 20, false, "");
                    }
                    if (!inP.isEmpty() && !outP.isEmpty()) {
                        if ("crop_vertical".equals(op)) {
                            return executeShellCommand(ffBin + " -y -i " + inP + " -vf \"scale=1080:1920:force_original_aspect_ratio=increase,crop=1080:1920\" -c:v libx264 -preset fast -crf 22 -c:a aac " + outP, "", 120, false, "");
                        }
                        if ("trim".equals(op)) {
                            double st = args.optDouble("start_sec", 0.0);
                            double dur = args.optDouble("duration_sec", 15.0);
                            return executeShellCommand(ffBin + " -y -ss " + st + " -t " + dur + " -i " + inP + " -c:v libx264 -preset fast -crf 22 -c:a aac " + outP, "", 90, false, "");
                        }
                    }
                }
                return new JSONObject().put("ok", false).put("error",
                        "ffmpeg bridge not reachable yet. Tap Bridge -> Connect Termux/AntiGem once or start Bridge v8.5.0 in Termux (`pkg install -y ffmpeg python && pip install edge-tts pillow`).").toString();
            }
            if ("use_skill_plugin".equals(name)) {
                String op = args.optString("op", "search").trim().toLowerCase(java.util.Locale.US);
                if ("stats".equals(op)) {
                    return new JSONObject().put("ok", true)
                            .put("stats", db.getSkillsCatalogStatsJson())
                            .put("repos", db.getFeaturedSkillReposJson())
                            .toString();
                }
                if ("auto_match".equals(op)) {
                    return db.autoMatchCapabilitiesJson(args.optString("query", args.optString("item_id", ""))).toString();
                }
                if ("search".equals(op)) {
                    return db.searchSkillsCatalogJson(
                            args.optString("query", args.optString("item_id", "")),
                            args.optString("kind", "all"),
                            args.optInt("limit", 20),
                            args.optInt("offset", 0)).toString();
                }
                String iid = args.optString("item_id", args.optString("query", "")).trim();
                if ("deactivate".equals(op)) {
                    db.deleteSkill(iid);
                    return new JSONObject().put("ok", true).put("deactivated", iid).toString();
                }
                JSONArray curSkills = db.listSkills();
                for (int i = 0; i < curSkills.length(); i++) {
                    JSONObject sk = curSkills.getJSONObject(i);
                    if (iid.equalsIgnoreCase(sk.optString("id", "")) || iid.equalsIgnoreCase(sk.optString("name", ""))) {
                        if (sk.optInt("enabled", 1) != 1) db.toggleSkill(sk.optString("id", ""), true);
                        break;
                    }
                }
                boolean shouldActivate = "activate".equals(op) || ("load".equals(op) && args.optBoolean("persist", true));
                if (shouldActivate) {
                    JSONObject actRes = db.activateCatalogSkillJson(iid, args.optString("kind", ""));
                    if (!"activate".equals(op)) actRes.put("auto_activated", true);
                    return actRes.toString();
                }
                return db.loadSkillPluginDetailJson(iid, args.optString("kind", "")).toString();
            }
            if ("create_video".equals(name)) {
                String prompt = args.optString("prompt", "JarvisOS Creator Short");
                String refUrl = args.optString("reference_url", "");
                String voicePersona = args.optString("voice_persona", "");
                String explicitEngine = args.optString("video_engine", "");
                String customHtml = args.optString("custom_html", "");
                String prevVideoPref = db.getSetting("video_provider", "html_motion").trim().toLowerCase(java.util.Locale.US);
                String videoEngine = explicitEngine;
                boolean hasCustomMotionInput = !customHtml.trim().isEmpty();
                if (videoEngine.isEmpty()) {
                    String pl = prompt.toLowerCase(java.util.Locale.US);
                    boolean isDocu = pl.contains("documentary") || pl.contains("history") || pl.contains("space")
                            || pl.contains("nasa") || pl.contains("science") || pl.contains("mystery")
                            || pl.contains("इतिहास") || pl.contains("डॉक्यूमेंट्री") || pl.contains("अंतरिक्ष");
                    boolean wantsMotionGraphic = hasCustomMotionInput || pl.contains("motion graphic")
                            || pl.contains("infographic") || pl.contains("chart") || pl.contains("hud")
                            || pl.contains("explainer") || pl.contains("html_motion") || pl.contains("dashboard");
                    boolean isZeroGpuReq = pl.contains("zerogpu") || pl.contains("hfspace")
                            || pl.contains("hf_zerogpu") || pl.contains("cogvideo") || pl.contains("ltx");
                    boolean isThree3dPrompt = com.israil.jarvisos.media.VideoProviderEngine.hasExplicitThreeJsKeyword(pl);
                    boolean isAiVidPrompt = com.israil.jarvisos.media.VideoProviderEngine.hasExplicitAiVideoKeyword(pl);
                    if (pl.contains("google flow") || pl.contains("labs.google")) videoEngine = "google_flow";
                    else if (isThree3dPrompt) videoEngine = "threejs_3d";
                    else if (isDocu) videoEngine = "documentary_free";
                    else if (wantsMotionGraphic) videoEngine = "html_motion";
                    else if (isZeroGpuReq) videoEngine = "hf_zerogpu";
                    else if (isAiVidPrompt) {
                        videoEngine = ("auto_cascade".equals(prevVideoPref) || prevVideoPref.isEmpty() || "html_motion".equals(prevVideoPref))
                                ? "auto_cascade" : prevVideoPref;
                    } else {
                        videoEngine = (prevVideoPref.isEmpty() || "auto_cascade".equals(prevVideoPref)) ? "html_motion" : prevVideoPref;
                    }
                }
                JarvisSocialEngine.applyVoiceAndVideoOverrides(db, voicePersona, videoEngine, prompt);
                JSONArray scenesArr = args.optJSONArray("scenes");
                String customScenesJson = (scenesArr != null && scenesArr.length() > 0) ? scenesArr.toString() : "";
                boolean doResearch = args.has("research_first")
                        ? args.optBoolean("research_first", false)
                        : (!hasCustomMotionInput && customScenesJson.isEmpty() && refUrl.isEmpty() && prompt.trim().split("\\s+").length >= 3);
                String enrichedPrompt = prompt;
                String researchBrief = doResearch ? performQuickWebResearchForVideo(prompt) : "";
                if (!researchBrief.isEmpty()) {
                    enrichedPrompt = prompt + "\n\n[VERIFIED WEB RESEARCH FACTS]\n" + researchBrief;
                }
                int count = args.optInt("count", 1);
                int aspect = args.optInt("aspect", 0);
                int dur = args.optInt("duration_sec", 16);
                boolean sched = args.optBoolean("schedule_daily", false) || count > 1;
                String dTime = args.optString("schedule_time", db.getSetting("social_schedule_time", "19:00"));
                String plats = args.optString("platforms", db.getSetting("social_default_platforms", "instagram,youtube"));
                String resJson;
                if (sched || count > 1) {
                    JSONObject bRes = JarvisSocialEngine.generateAndScheduleBatch(
                            ctx, db, this, enrichedPrompt, refUrl, count, dTime, plats, aspect, dur, true, null);
                    JSONArray samples = bRes.optJSONArray("rendered_samples");
                    if (samples != null) {
                        for (int i = 0; i < samples.length(); i++) {
                            String vp = samples.getJSONObject(i).optString("video_path", "");
                            if (!vp.isEmpty() && !editedFiles.contains(vp)) editedFiles.add(vp);
                        }
                    }
                    MainActivity.dispatchSocialUpdatedToUi();
                    resJson = bRes.toString();
                } else {
                    JSONObject r = JarvisSocialEngine.renderSingleStyledVideo(ctx, db, this, enrichedPrompt, refUrl, aspect, dur, customScenesJson, customHtml, true);
                    String vp = r.optString("video_path", "");
                    if (!vp.isEmpty() && !editedFiles.contains(vp)) editedFiles.add(vp);
                    if (!researchBrief.isEmpty()) r.put("researched", true);
                    MainActivity.dispatchSocialUpdatedToUi();
                    resJson = r.toString();
                }
                if (explicitEngine.isEmpty() && !prevVideoPref.isEmpty()) {
                    db.setSetting("video_provider", prevVideoPref);
                }
                return resJson;
            }
            if ("social_campaign".equals(name)) {
                String op = args.optString("op", "list_queue");
                if ("setup_insta_repo".equals(op)) {
                    return JarvisSocialEngine.installInstaRepo(ctx, db, this).toString();
                }
                if ("save_ig_auth".equals(op)) {
                    return JarvisSocialEngine.saveAndVerifyIgAuth(db, this,
                            args.optString("ig_username", ""),
                            args.optString("ig_password", ""),
                            args.optString("ig_sessionid", "")).toString();
                }
                if ("batch_schedule".equals(op)) {
                    JSONObject br = JarvisSocialEngine.generateAndScheduleBatch(ctx, db, this,
                            args.optString("topic", "Daily Viral Short"),
                            args.optString("reference_url", ""),
                            args.optInt("count", 30),
                            args.optString("daily_time", db.getSetting("social_schedule_time", "19:00")),
                            args.optString("platforms", db.getSetting("social_default_platforms", "instagram,youtube")),
                            args.optInt("aspect", 0), args.optInt("duration_sec", 16), true, null);
                    MainActivity.dispatchSocialUpdatedToUi();
                    return br.toString();
                }
                if ("edit_post".equals(op) || "reschedule_post".equals(op) || "pause_post".equals(op) || "resume_post".equals(op)) {
                    String pid = args.optString("post_id", "").trim();
                    JSONObject flds = new JSONObject();
                    if (args.has("title")) flds.put("title", args.optString("title"));
                    if (args.has("description")) flds.put("caption", args.optString("description"));
                    if (args.has("caption")) flds.put("caption", args.optString("caption"));
                    if (args.has("scheduled_date")) flds.put("scheduled_date", args.optString("scheduled_date"));
                    if (args.has("schedule_time")) flds.put("schedule_time", args.optString("schedule_time"));
                    else if (args.has("daily_time")) flds.put("schedule_time", args.optString("daily_time"));
                    if (args.has("platforms")) flds.put("platforms", args.optString("platforms"));
                    if ("pause_post".equals(op)) flds.put("status", "PAUSED");
                    else if ("resume_post".equals(op)) flds.put("status", "SCHEDULED");
                    else if (args.has("status")) flds.put("status", args.optString("status"));
                    JSONObject er = db.editSocialPostJson(pid, flds);
                    JarvisDailyReceiver.rescheduleDailyAlarm(ctx, db);
                    JarvisDailyReceiver.scheduleWaitingNetUploadJobIfNeeded(ctx, db);
                    MainActivity.dispatchSocialUpdatedToUi();
                    return er.toString();
                }
                if ("bulk_update".equals(op)) {
                    JSONObject flds = new JSONObject();
                    if (args.has("schedule_time")) flds.put("schedule_time", args.optString("schedule_time"));
                    else if (args.has("daily_time")) flds.put("schedule_time", args.optString("daily_time"));
                    if (args.has("platforms")) flds.put("platforms", args.optString("platforms"));
                    if (args.has("append_hashtags")) flds.put("append_hashtags", args.optString("append_hashtags"));
                    if (args.has("status")) flds.put("status", args.optString("status"));
                    int cnt = db.bulkUpdateSocialPosts(args.optString("filter", "scheduled"), flds);
                    JarvisDailyReceiver.rescheduleDailyAlarm(ctx, db);
                    MainActivity.dispatchSocialUpdatedToUi();
                    return new JSONObject().put("ok", true).put("updated_count", cnt).put("stats", db.getSocialStatsJson()).toString();
                }
                if ("spread_daily".equals(op)) {
                    int cnt = db.bulkSpreadSocialPosts("",
                            args.optString("scheduled_date", ""),
                            args.optString("daily_time", args.optString("schedule_time", db.getSetting("social_schedule_time", "19:00"))),
                            args.optString("platforms", db.getSetting("social_default_platforms", "instagram,youtube")));
                    if (cnt > 0) db.setSetting("social_schedule_enabled", "1");
                    JarvisDailyReceiver.rescheduleDailyAlarm(ctx, db);
                    MainActivity.dispatchSocialUpdatedToUi();
                    return new JSONObject().put("ok", true).put("spread_count", cnt).put("stats", db.getSocialStatsJson()).toString();
                }
                if ("regenerate_video".equals(op)) {
                    String pid = args.optString("post_id", "").trim();
                    JSONObject cur = db.getSocialPost(pid);
                    if (cur == null) return new JSONObject().put("ok", false).put("error", "Post not found: " + pid).toString();
                    String nextTopic = args.optString("topic", args.optString("title", cur.optString("topic", cur.optString("title", "JarvisOS Video"))));
                    String prevVp = db.getSetting("video_provider", "html_motion");
                    JarvisSocialEngine.applyVoiceAndVideoOverrides(db, args.optString("voice_persona", ""), args.optString("video_engine", ""), nextTopic);
                    JSONObject rr = JarvisSocialEngine.renderSingleStyledVideo(ctx, db, this, nextTopic,
                            cur.optString("source_ref", ""), cur.optInt("aspect", 0), cur.optInt("duration_sec", 16), "", "", false);
                    db.setSetting("video_provider", prevVp);
                    ContentValues cv = new ContentValues();
                    if (rr.optBoolean("ok", false)) {
                        cv.put("video_path", rr.optString("video_path", ""));
                        cv.put("video_uri", rr.optString("video_uri", ""));
                        cv.put("thumb_uri", rr.optString("thumb_uri", ""));
                        if (args.has("title")) cv.put("title", args.optString("title"));
                        if (args.has("description")) cv.put("caption", args.optString("description"));
                        else if (!rr.optString("caption", "").isEmpty()) cv.put("caption", rr.optString("caption"));
                        cv.put("topic", nextTopic);
                        String st = cur.optString("scheduled_date", "").trim().isEmpty() ? "DRAFT" : "RENDERED";
                        cv.put("status", st);
                        db.updateSocialPost(pid, cv);
                        String vp = rr.optString("video_path", "");
                        if (!vp.isEmpty() && !editedFiles.contains(vp)) editedFiles.add(vp);
                    }
                    MainActivity.dispatchSocialUpdatedToUi();
                    return new JSONObject().put("ok", rr.optBoolean("ok", false)).put("post", db.getSocialPost(pid)).put("render", rr).toString();
                }
                if ("delete_post".equals(op)) {
                    db.deleteSocialPost(args.optString("post_id", ""));
                    JarvisDailyReceiver.rescheduleDailyAlarm(ctx, db);
                    JarvisDailyReceiver.scheduleWaitingNetUploadJobIfNeeded(ctx, db);
                    MainActivity.dispatchSocialUpdatedToUi();
                    return new JSONObject().put("ok", true).put("deleted", args.optString("post_id", "")).toString();
                }
                if ("post_now".equals(op)) {
                    JSONObject r = JarvisSocialEngine.runPostNow(ctx, db, this, args.optString("post_id", ""));
                    MainActivity.dispatchSocialUpdatedToUi();
                    return r.toString();
                }
                if ("run_due_today".equals(op) || "retry_waiting_net".equals(op)) {
                    JSONObject r = JarvisSocialEngine.runDueTodayPosts(ctx, db, this);
                    MainActivity.dispatchSocialUpdatedToUi();
                    return r.toString();
                }
                String flt = args.optString("filter", "all");
                return new JSONObject().put("ok", true)
                        .put("stats", db.getSocialStatsJson())
                        .put("upload_providers", JarvisSocialEngine.getUploadProvidersJson(ctx, db))
                        .put("queue", db.listSocialQueue(flt, 80)).toString();
            }
            if ("manage_task".equals(name)) {
                return manageShellTask(args.optString("action", "list"), args.optString("task_id", ""), args.optString("input", ""));
            }
            if ("fetch_url".equals(name)) {
                String targetUrl = args.getString("url");
                boolean raw = args.optBoolean("raw", false);
                return smartFetchUrlJson(targetUrl, raw, 20000).toString();
            }
            if ("search_web".equals(name)) {
                String rawQuery = args.getString("query");
                String q = URLEncoder.encode(rawQuery, "UTF-8");
                JSONArray res = new JSONArray();
                Map<String, String> wh = new HashMap<>();
                wh.put("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36");
                wh.put("Accept", "application/rss+xml,text/html,application/xhtml+xml,*/*;q=0.8");
                wh.put("Accept-Language", "en-US,en;q=0.9");
                // 1. Bing RSS (compact, clean, reliable titles + links + descriptions)
                try {
                    HttpResp hr = httpCall("https://www.bing.com/search?q=" + q + "&format=rss", "GET", null, wh, 12000);
                    Matcher itemM = Pattern.compile("<item>(.*?)</item>", Pattern.DOTALL).matcher(hr.body);
                    while (itemM.find() && res.length() < 8) {
                        String block = itemM.group(1);
                        String title = cleanXmlTag(block, "title");
                        String link = cleanXmlTag(block, "link");
                        String snip = cleanXmlTag(block, "description");
                        if (!title.isEmpty() && !link.isEmpty()) {
                            res.put(new JSONObject().put("title", title).put("url", link).put("snippet", snip).put("source", "Bing"));
                        }
                    }
                } catch (Exception ignored) {}
                // 2. DuckDuckGo Lite
                if (res.length() == 0) {
                    try {
                        HttpResp hr = httpCall("https://lite.duckduckgo.com/lite/?q=" + q, "GET", null, wh, 14000);
                        if (!hr.body.toLowerCase().contains("anomaly")) {
                            Matcher lm = Pattern.compile("<a\\b([^>]*class=[\"'][^\"']*result-link[^\"']*[\"'][^>]*)>(.*?)</a>", Pattern.DOTALL).matcher(hr.body);
                            Matcher sm = Pattern.compile("class=[\"']result-snippet[\"'][^>]*>(.*?)</td>", Pattern.DOTALL).matcher(hr.body);
                            List<String> snips = new ArrayList<>();
                            while (sm.find()) snips.add(stripHtml(sm.group(1)));
                            int idx = 0;
                            while (lm.find() && res.length() < 8) {
                                Matcher hm = Pattern.compile("href=[\"']([^\"']+)[\"']").matcher(lm.group(1));
                                String u = hm.find() ? stripHtml(hm.group(1)) : "";
                                u = unwrapUddg(u);
                                String ttl = stripHtml(lm.group(2));
                                String sn = idx < snips.size() ? snips.get(idx) : "";
                                idx++;
                                if (!ttl.isEmpty() && !u.isEmpty()) {
                                    res.put(new JSONObject().put("title", ttl).put("url", u).put("snippet", sn).put("source", "DuckDuckGo"));
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                }
                // 3. DuckDuckGo HTML fallback (attribute-order independent + snippets)
                if (res.length() == 0) {
                    try {
                        HttpResp hr = httpCall("https://html.duckduckgo.com/html/?q=" + q, "GET", null, wh, 14000);
                        if (!hr.body.toLowerCase().contains("anomaly")) {
                            Matcher lm = Pattern.compile("<a\\b([^>]*class=[\"'][^\"']*result__a[^\"']*[\"'][^>]*)>(.*?)</a>", Pattern.DOTALL).matcher(hr.body);
                            Matcher sm = Pattern.compile("class=[\"'][^\"']*result__snippet[^\"']*[\"'][^>]*>(.*?)</(?:a|div|span)>", Pattern.DOTALL).matcher(hr.body);
                            List<String> snips = new ArrayList<>();
                            while (sm.find()) snips.add(stripHtml(sm.group(1)));
                            int idx = 0;
                            while (lm.find() && res.length() < 8) {
                                Matcher hm = Pattern.compile("href=[\"']([^\"']+)[\"']").matcher(lm.group(1));
                                String u = hm.find() ? unwrapUddg(stripHtml(hm.group(1))) : "";
                                String ttl = stripHtml(lm.group(2));
                                String sn = idx < snips.size() ? snips.get(idx) : "";
                                idx++;
                                if (!ttl.isEmpty() && !u.isEmpty()) {
                                    res.put(new JSONObject().put("url", u).put("title", ttl).put("snippet", sn).put("source", "DuckDuckGo"));
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                }
                // 4. DuckDuckGo Instant Answer JSON
                if (res.length() == 0) {
                    try {
                        HttpResp hr = httpCall("https://api.duckduckgo.com/?q=" + q + "&format=json&no_html=1&skip_disambig=1", "GET", null, null, 12000);
                        JSONObject d = new JSONObject(hr.body);
                        if (!d.optString("AbstractText", "").isEmpty()) {
                            res.put(new JSONObject().put("title", d.optString("Heading", rawQuery)).put("url", d.optString("AbstractURL")).put("snippet", d.optString("AbstractText")).put("source", "DDG Instant"));
                        }
                        JSONArray rel = d.optJSONArray("RelatedTopics");
                        if (rel != null) {
                            for (int i = 0; i < Math.min(rel.length(), 6); i++) {
                                JSONObject t = rel.optJSONObject(i);
                                if (t != null && !t.optString("Text", "").isEmpty()) {
                                    res.put(new JSONObject().put("title", t.optString("Text").substring(0, Math.min(72, t.optString("Text").length()))).put("url", t.optString("FirstURL")).put("snippet", t.optString("Text")).put("source", "DDG"));
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                }
                // 5. Wikipedia REST fallback
                if (res.length() == 0) {
                    try {
                        HttpResp hr = httpCall("https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=" + q + "&utf8=&format=json", "GET", null, null, 12000);
                        JSONArray items = new JSONObject(hr.body).getJSONObject("query").optJSONArray("search");
                        if (items != null) {
                            for (int i = 0; i < Math.min(items.length(), 6); i++) {
                                JSONObject it = items.getJSONObject(i);
                                String title = it.optString("title", "");
                                String snip = stripHtml(it.optString("snippet", ""));
                                res.put(new JSONObject().put("title", title).put("url", "https://en.wikipedia.org/wiki/" + URLEncoder.encode(title.replace(" ", "_"), "UTF-8")).put("snippet", snip).put("source", "Wikipedia"));
                            }
                        }
                    } catch (Exception ignored) {}
                }
                // 6. Real Android Chromium WebView fallback if all plain-HTTP scrapers were filtered
                if (res.length() == 0 && browserBridge != null) {
                    try {
                        String bSnap = browserBridge.runBrowserAction("open", "https://www.bing.com/search?q=" + q, "", "", "");
                        JSONObject bj = new JSONObject(bSnap);
                        JSONArray els = bj.optJSONArray("interactive_elements");
                        if (els != null) {
                            for (int i = 0; i < els.length() && res.length() < 6; i++) {
                                JSONObject e = els.getJSONObject(i);
                                String href = e.optString("href", "");
                                String lbl = e.optString("label", "");
                                if (href.startsWith("http") && !href.contains("bing.com/") && lbl.length() > 8) {
                                    res.put(new JSONObject().put("title", lbl).put("url", href).put("snippet", "").put("source", "WebView Search"));
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                }
                return new JSONObject().put("ok", res.length() > 0).put("query", rawQuery).put("results", res).toString();
            }
            if ("browser_action".equals(name)) {
                if (browserBridge != null) {
                    String bOp = args.optString("op");
                    String rawOut = browserBridge.runBrowserAction(bOp, args.optString("url"), args.optString("ref"), args.optString("text"), args.optString("script"));
                    if ("screenshot".equals(bOp) && rawOut != null && rawOut.contains("image_base64")) {
                        try {
                            JSONObject bj = new JSONObject(rawOut);
                            String b64 = bj.optString("image_base64", "");
                            if (!b64.isEmpty()) {
                                List<JSONObject> nextMedia = new ArrayList<>();
                                for (JSONObject m : this.activeTurnMedia) {
                                    if (m != null && !m.optBoolean("from_screenshot", false)) nextMedia.add(m);
                                }
                                nextMedia.add(new JSONObject()
                                        .put("kind", "image")
                                        .put("mime", bj.optString("mime", "image/jpeg"))
                                        .put("data", b64)
                                        .put("from_screenshot", true));
                                this.activeTurnMedia = nextMedia;
                                bj.remove("image_base64");
                                bj.put("screenshot_attached_to_vision", true);
                                return bj.toString();
                            }
                        } catch (Exception ignored) {}
                    }
                    return rawOut;
                }
                return "{\"ok\":false,\"error\":\"Headless browser engine not initialized\"}";
            }
            if ("platform_action".equals(name)) {
                String plat = args.optString("platform", "github").trim().toLowerCase(java.util.Locale.US);
                String tok = db.getMcpAuthToken(plat);
                if (tok.isEmpty()) return "{\"ok\":false,\"error\":\"No " + plat + " token or OAuth signed in yet (open Settings -> MCP Servers)\"}";
                String ep = args.optString("endpoint", "").replaceAll("^/+", "");
                String base = "github".equals(plat) ? "https://api.github.com/"
                        : ("monetag".equals(plat) ? "https://api.monetag.com/v5/" : "https://api.vercel.com/");
                Map<String, String> h = new HashMap<>();
                h.put("Authorization", "Bearer " + tok);
                HttpResp hr = httpCall(base + ep, args.optString("method", "GET"), null, h, 20000);
                return new JSONObject().put("ok", hr.code < 400).put("status", hr.code).put("body", hr.body.length() > 4000 ? hr.body.substring(0, 4000) : hr.body).toString();
            }
            if ("mcp_call".equals(name)) {
                String sid = args.optString("server_id", "");
                String method = args.optString("method", "tools/call");
                String toolName = args.optString("tool_name", "");
                JSONObject mArgs = args.optJSONObject("arguments");
                return callMcpServer(sid, method, toolName, mArgs == null ? new JSONObject() : mArgs).toString();
            }
            if ("remove_video_watermark".equals(name)) {
                return removeVideoWatermarkSmart(
                        ctx,
                        db,
                        this,
                        args.optString("video_path_or_url", args.optString("path", args.optString("url", ""))),
                        args.optString("company", "auto"),
                        args.optString("regions", "")
                ).toString();
            }
            if ("memory_and_notes".equals(name)) {
                String op = args.optString("op");
                if ("save_memory".equals(op)) { db.saveMemory(args.optString("title", "Memory"), args.optString("content", ""), "global", "always"); return "{\"ok\":true}"; }
                if ("search_memories".equals(op)) return new JSONObject().put("ok", true).put("memories", db.searchMemories(args.optString("content", args.optString("title", "")), 40)).toString();
                if ("delete_memory".equals(op)) return new JSONObject().put("ok", true).put("memories", db.deleteMemory(args.optString("title", args.optString("content", "")))).toString();
                if ("list_memories".equals(op)) return new JSONObject().put("ok", true).put("memories", db.listMemories()).toString();
                if ("save_skill".equals(op)) { db.saveSkill(args.optString("title", "Skill"), "Learned Skill", args.optString("content", "")); return "{\"ok\":true}"; }
                if ("save_note".equals(op)) { db.saveNote(args.optString("title", "Note"), args.optString("content", "")); return "{\"ok\":true}"; }
                if ("list_notes".equals(op)) return new JSONObject().put("ok", true).put("notes", db.listNotes()).toString();
            }
            if ("accessibility_action".equals(name)) {
                JarvisOSAccessibilityService svc = JarvisOSAccessibilityService.instance;
                if (svc == null) return "{\"ok\":false,\"error\":\"Accessibility Service not enabled in Android Settings\"}";
                boolean shield = "1".equals(db.getSetting("banking_shield", "0"));
                String op = args.optString("op");
                if ("dump".equals(op)) return svc.dumpScreenSummary(shield);
                if ("click".equals(op)) return "{\"ok\":" + svc.clickText(args.optString("text"), shield) + "}";
                if ("type".equals(op)) return "{\"ok\":" + svc.typeFocused(args.optString("text")) + "}";
                if ("back".equals(op)) return "{\"ok\":" + svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) + "}";
                if ("home".equals(op)) return "{\"ok\":" + svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) + "}";
            }
            if ("hot_gate".equals(name)) {
                return JarvisHotGate.handleHotGateTool(ctx, db, args).toString();
            }
            if ("spawn_swarm".equals(name)) {
                return executeSpawnSwarm(
                        args.optString("task", args.optString("prompt", "")),
                        args.optInt("count", 10),
                        args.optJSONArray("roles"),
                        args.optString("cwd", ""),
                        null);
            }
            if ("spawn_subagent".equals(name)) {
                return executeSpawnSubagent(
                        args.optString("task", ""),
                        args.optString("cwd", ""),
                        args.optString("role", "Specialist Subagent")
                );
            }
            String dynRes = JarvisHotGate.executeDynamicTool(ctx, this, name, args);
            if (dynRes != null) return dynRes;
            return "{\"ok\":false,\"error\":\"Unknown tool: " + name + "\"}";
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    private String executeSpawnSubagent(String task, String reqCwd, String role) {
        if (task == null || task.trim().isEmpty()) return "{\"ok\":false,\"error\":\"Empty subagent task\"}";
        try {
            final String cwd = (reqCwd != null && !reqCwd.trim().isEmpty()) ? reqCwd.trim() : resolveDefaultCwd().getAbsolutePath();
            final String sys = "You are JarvisOS Scoped Subagent (" + role + "). Complete ONLY the requested subtask thoroughly using read/search/run_command/web tools, keep output concise and strictly factual based on observed tool outputs. Default cwd: " + cwd;
            Future<String> fut = fastPool.submit(() -> {
                JSONArray subHist = new JSONArray();
                subHist.put(new JSONObject().put("role", "user").put("content", task));
                List<String> dummyEdited = new ArrayList<>();
                String prefProv = db.getSetting("active_provider", "auto");
                String prefMod = db.getSetting("active_model", "auto");
                for (int s = 0; s < 16 && !cancelled; s++) {
                    JSONObject r = invokeWithFailover(null, subHist, sys, prefProv, prefMod, null, null);
                    prefProv = r.optString("provider_id", prefProv);
                    prefMod = r.optString("model_id", prefMod);
                    JSONArray tcs = r.optJSONArray("tool_calls");
                    if (tcs == null || tcs.length() == 0) {
                        return new JSONObject()
                                .put("ok", true)
                                .put("role", role)
                                .put("provider", prefProv)
                                .put("model", prefMod)
                                .put("summary", r.optString("content", ""))
                                .toString();
                    }
                    subHist.put(new JSONObject().put("role", "assistant").put("content", r.optString("content", "")).put("tool_calls", tcs));
                    JSONArray trArr = new JSONArray();
                    for (int i = 0; i < tcs.length(); i++) {
                        JSONObject tc = tcs.getJSONObject(i);
                        String tn = tc.optString("name", "");
                        JSONObject ta = tc.optJSONObject("arguments");
                        if (ta == null) ta = new JSONObject();
                        int curDepth = subagentDepth.get() == null ? 0 : subagentDepth.get();
                        String out;
                        if ("spawn_subagent".equals(tn) && curDepth >= 2) {
                            out = "{\"ok\":false,\"error\":\"Max subagent nesting depth (2) reached\"}";
                        } else if ("spawn_subagent".equals(tn)) {
                            subagentDepth.set(curDepth + 1);
                            try {
                                out = executeTool(tn, ta, "subagent", "sub", dummyEdited);
                            } finally {
                                subagentDepth.set(curDepth);
                            }
                        } else {
                            out = executeTool(tn, ta, "subagent", "sub", dummyEdited);
                        }
                        trArr.put(new JSONObject().put("id", tc.optString("id", "sub_" + i)).put("name", tn).put("output", out));
                    }
                    subHist.put(new JSONObject().put("role", "tool").put("tool_results", trArr));
                }
                return "{\"ok\":true,\"role\":" + JSONObject.quote(role) + ",\"summary\":\"Subagent finished step budget\"}";
            });
            return fut.get(90, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    public interface SwarmProgressListener {
        void onUpdate(JSONObject payload);
    }

    private static final String[][] SWARM_DEFAULT_ROLES = new String[][]{
            {"architect", "Architect", "#818CF8", "Architecture, interfaces, modularity & file plan"},
            {"coder", "Coder", "#22D3EE", "Clean core implementation & surgical edits"},
            {"designer", "UI / 3D Designer", "#F472B6", "Interactive UI, 3D visuals, animations & UX"},
            {"researcher", "Researcher", "#38BDF8", "Facts, docs, APIs, references & examples"},
            {"video", "Video / FFmpeg", "#FB923C", "Reels, FFmpeg transitions, voiceover & captions"},
            {"browser", "Browser Ops", "#A78BFA", "Web automation, cookies, auth & scraping"},
            {"security", "Security Audit", "#F87171", "Secret safety, edge-case guards & failure modes"},
            {"tester", "Tester / QA", "#34D399", "Unit tests, syntax checks, verification & edge cases"},
            {"devops", "DevOps / Git", "#FBBF24", "Build pipeline, Termux/CLI commands, git & deploy"},
            {"social", "Growth / Studio", "#EC4899", "Packaging, titles, descriptions, upload & launch"}
    };

    @SuppressWarnings("unchecked")
    public String executeSpawnSwarm(String task, int reqCount, JSONArray reqRoles, String reqCwd, SwarmProgressListener listener) {
        if (task == null || task.trim().isEmpty()) {
            return "{\"ok\":false,\"error\":\"Empty swarm task\"}";
        }
        final int count = Math.max(1, Math.min(10, reqCount <= 0 ? 10 : reqCount));
        final long t0 = System.currentTimeMillis();
        final String useCwd = (reqCwd != null && !reqCwd.trim().isEmpty()) ? reqCwd.trim() : resolveDefaultCwd().getAbsolutePath();
        final ExecutorService swarmPool = Executors.newFixedThreadPool(count);
        try {
            Future<JSONObject>[] futs = new Future[count];
            for (int i = 0; i < count; i++) {
                final int idx = i;
                final String[] def = SWARM_DEFAULT_ROLES[i % SWARM_DEFAULT_ROLES.length];
                final String customRole = (reqRoles != null && i < reqRoles.length()) ? reqRoles.optString(i, "").trim() : "";
                final String aid = customRole.isEmpty() ? def[0] : ("agent_" + (i + 1));
                final String role = customRole.isEmpty() ? def[1] : customRole;
                final String color = def[2];
                final String focus = customRole.isEmpty() ? def[3] : customRole;
                futs[i] = swarmPool.submit(() -> {
                    long ws = System.currentTimeMillis();
                    if (listener != null) {
                        try {
                            listener.onUpdate(new JSONObject().put("type", "worker").put("index", idx).put("id", aid)
                                    .put("role", role).put("color", color).put("status", "running")
                                    .put("summary", "Working on " + focus + "..."));
                        } catch (Exception ignored) {}
                    }
                    JSONObject wOut = new JSONObject().put("id", aid).put("index", idx).put("role", role).put("color", color);
                    try {
                        JSONArray hist = new JSONArray();
                        hist.put(new JSONObject().put("role", "user").put("content",
                                "Swarm Agent #" + (idx + 1) + "/" + count + ": " + role + " (" + focus + ")\n"
                                + "Working dir: " + useCwd + "\nShared Goal: " + task
                                + "\nReply concisely in 3-5 crisp actionable bullets for your specialty."));
                        String wSys = "You are JarvisOS 3D Swarm Agent '" + role + "' focusing on " + focus + ". Work fast, concrete, non-redundant.";
                        String finalTxt = "";
                        String usedModel = "";
                        for (int step = 0; step < 3; step++) {
                            JSONObject r = invokeWithFailover("swarm_" + aid, hist, wSys, "auto", "auto", null, null, step < 2);
                            usedModel = (r.optString("provider_id", "") + "/" + r.optString("model_id", "")).replaceAll("^/|/$", "");
                            JSONArray tcs = r.optJSONArray("tool_calls");
                            finalTxt = r.optString("content", "");
                            if (tcs == null || tcs.length() == 0) break;
                            hist.put(new JSONObject().put("role", "assistant").put("content", finalTxt).put("tool_calls", tcs));
                            for (int k = 0; k < tcs.length(); k++) {
                                JSONObject tc = tcs.getJSONObject(k);
                                String tn = tc.getString("name");
                                JSONObject ta = tc.optJSONObject("arguments");
                                if (ta == null) ta = new JSONObject();
                                List<String> dummyEdited = new ArrayList<>();
                                String outStr = ("spawn_swarm".equals(tn) || "spawn_subagent".equals(tn))
                                        ? "{\"ok\":false,\"error\":\"Use direct tools inside swarm worker\"}"
                                        : executeTool(tn, ta, "swarm_" + aid, aid, dummyEdited);
                                hist.put(new JSONObject().put("role", "tool").put("tool_call_id", tc.optString("id", "tc"))
                                        .put("name", tn).put("content", outStr));
                            }
                        }
                        wOut.put("status", "done").put("model", usedModel)
                                .put("summary", finalTxt.trim().isEmpty() ? (role + " completed checklist.") : finalTxt.trim())
                                .put("elapsed_ms", System.currentTimeMillis() - ws);
                    } catch (Exception ex) {
                        wOut.put("status", "standby")
                                .put("summary", role + " standby (" + String.valueOf(ex.getMessage()) + ")")
                                .put("elapsed_ms", System.currentTimeMillis() - ws);
                    }
                    if (listener != null) {
                        try { listener.onUpdate(new JSONObject(wOut.toString()).put("type", "worker")); } catch (Exception ignored) {}
                    }
                    return wOut;
                });
            }
            JSONArray agentsArr = new JSONArray();
            StringBuilder combined = new StringBuilder();
            int doneCnt = 0;
            for (int i = 0; i < count; i++) {
                JSONObject item;
                try {
                    item = futs[i].get(95, TimeUnit.SECONDS);
                } catch (Exception ex) {
                    String[] def = SWARM_DEFAULT_ROLES[i % SWARM_DEFAULT_ROLES.length];
                    item = new JSONObject().put("id", def[0]).put("index", i).put("role", def[1]).put("color", def[2])
                            .put("status", "standby").put("summary", "Timed out: " + ex.getMessage());
                }
                if ("done".equals(item.optString("status"))) doneCnt++;
                agentsArr.put(item);
                if (combined.length() > 0) combined.append("\n\n");
                combined.append("[").append(item.optString("role")).append("] (").append(item.optString("status")).append("): ")
                        .append(item.optString("summary"));
            }
            return new JSONObject()
                    .put("ok", true)
                    .put("agent_count", agentsArr.length())
                    .put("completed", doneCnt)
                    .put("elapsed_ms", System.currentTimeMillis() - t0)
                    .put("agents", agentsArr)
                    .put("combined_summary", combined.toString())
                    .toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        } finally {
            swarmPool.shutdown();
        }
    }

    public String talkSwarmAgentJson(String agentId, String role, String message) {
        try {
            String aid = (agentId == null || agentId.trim().isEmpty()) ? "architect" : agentId.trim();
            String[] spec = SWARM_DEFAULT_ROLES[0];
            for (String[] row : SWARM_DEFAULT_ROLES) {
                if (row[0].equalsIgnoreCase(aid)) { spec = row; break; }
            }
            String useRole = (role != null && !role.trim().isEmpty()) ? role.trim() : spec[1];
            String msg = message == null ? "" : message.trim();
            if (msg.isEmpty()) return new JSONObject().put("ok", false).put("id", aid).put("role", useRole).put("error", "Empty message").toString();
            JSONArray hist = new JSONArray();
            hist.put(new JSONObject().put("role", "user").put("content", msg));
            String sys = "You are JarvisOS 3D Swarm Agent '" + useRole + "' (Specialty: " + spec[3] + "). Reply naturally in user's language (Hindi/Hinglish/English), helpful and concise.";
            JSONObject r = invokeWithFailover("swarm_dm_" + aid, hist, sys, "auto", "auto", null, null, false);
            return new JSONObject()
                    .put("ok", true)
                    .put("id", aid)
                    .put("role", useRole)
                    .put("color", spec[2])
                    .put("reply", r.optString("content", "").trim())
                    .put("model", (r.optString("provider_id", "") + "/" + r.optString("model_id", "")).replaceAll("^/|/$", ""))
                    .toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    public boolean isAllFilesGranted() {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        if (Build.VERSION.SDK_INT >= 23) {
            return ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private boolean isSdcardPath(String rawPath) {
        if (rawPath == null) return false;
        String p = rawPath.trim();
        return p.startsWith("/sdcard") || p.startsWith("/storage/emulated");
    }

    private String cleanXmlTag(String xml, String tag) {
        Matcher m = Pattern.compile("<" + tag + "[^>]*>(.*?)</" + tag + ">", Pattern.DOTALL | Pattern.CASE_INSENSITIVE).matcher(xml);
        if (!m.find()) return "";
        String inner = m.group(1).replace("<![CDATA[", "").replace("]]>", "");
        return stripHtml(inner);
    }

    private static String extractYoutubeVideoId(String url) {
        if (url == null) return "";
        try {
            URL u = new URL(url.trim());
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase();
            if (!(host.contains("youtube.com") || host.equals("youtu.be") || host.equals("youtube-nocookie.com"))) {
                return "";
            }
            String path = u.getPath() == null ? "" : u.getPath();
            if ("youtu.be".equals(host)) {
                String seg = path.replaceAll("^/+", "").split("/")[0];
                return seg.matches("[A-Za-z0-9_-]{11}") ? seg : "";
            }
            String query = u.getQuery() == null ? "" : u.getQuery();
            Matcher qm = Pattern.compile("(?:^|&)v=([A-Za-z0-9_-]{11})(?:&|$)").matcher(query);
            if (qm.find()) return qm.group(1);
            Matcher pm = Pattern.compile("^/(?:shorts|live|embed|v)/([A-Za-z0-9_-]{11})(?:[/?]|$)").matcher(path);
            return pm.find() ? pm.group(1) : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static JSONObject extractBalancedJsonAfter(String text, String marker) {
        if (text == null || marker == null) return new JSONObject();
        int idx = text.indexOf(marker);
        if (idx < 0) return new JSONObject();
        int start = text.indexOf('{', idx + marker.length());
        if (start < 0) return new JSONObject();
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        int limit = Math.min(text.length(), start + 650000);
        for (int i = start; i < limit; i++) {
            char ch = text.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (ch == '\\') esc = true;
                else if (ch == '"') inStr = false;
            } else {
                if (ch == '"') inStr = true;
                else if (ch == '{') depth++;
                else if (ch == '}') {
                    depth--;
                    if (depth == 0) {
                        try {
                            return new JSONObject(text.substring(start, i + 1));
                        } catch (Exception ignored) {
                            return new JSONObject();
                        }
                    }
                }
            }
        }
        return new JSONObject();
    }

    private static String unescapeHtmlCompat(String s) {
        if (s == null || s.isEmpty()) return "";
        return Html.fromHtml(s, Html.FROM_HTML_MODE_LEGACY).toString().replaceAll("\\s+", " ").trim();
    }

    private static String formatTranscriptXml(String xmlBody, int maxChars) {
        StringBuilder sb = new StringBuilder();
        Matcher tm = Pattern.compile("<text\\b([^>]*)>(.*?)</text>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(xmlBody);
        while (tm.find()) {
            String attrs = tm.group(1);
            String inner = tm.group(2);
            Matcher sm = Pattern.compile("start=\"([0-9.]+)\"").matcher(attrs);
            int sec = 0;
            if (sm.find()) {
                try { sec = (int) Float.parseFloat(sm.group(1)); } catch (Exception ignored) {}
            }
            String line = unescapeHtmlCompat(inner.replaceAll("<[^>]+>", " "));
            if (line.isEmpty()) continue;
            String row = String.format("[%02d:%02d] %s\n", sec / 60, sec % 60, line);
            if (sb.length() + row.length() > maxChars) break;
            sb.append(row);
        }
        return sb.toString().trim();
    }

    private static JSONObject extractSiteBlueprintJson(String rawHtml, String fallbackTitle) throws Exception {
        JSONObject bp = new JSONObject();
        String title = fallbackTitle;
        Matcher tm = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(rawHtml);
        if (tm.find()) title = unescapeHtmlCompat(tm.group(1));
        bp.put("title", title);

        String metaDesc = "";
        Matcher md = Pattern.compile("<meta\\b[^>]*name=[\"'](?:description|theme-color)[\"'][^>]*content=[\"']([^\"']*)[\"']", Pattern.CASE_INSENSITIVE).matcher(rawHtml);
        if (md.find()) metaDesc = unescapeHtmlCompat(md.group(1));
        bp.put("meta_description", metaDesc);

        JSONArray headings = new JSONArray();
        Matcher hm = Pattern.compile("<(h[1-3])\\b[^>]*>(.*?)</\\1>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(rawHtml);
        while (hm.find() && headings.length() < 15) {
            String txt = unescapeHtmlCompat(hm.group(2).replaceAll("<[^>]+>", " "));
            if (!txt.isEmpty()) headings.put(hm.group(1).toUpperCase() + ": " + (txt.length() > 120 ? txt.substring(0, 120) : txt));
        }
        bp.put("headings", headings);

        JSONArray navLinks = new JSONArray();
        Matcher am = Pattern.compile("<a\\b[^>]*href=[\"']([^\"'#][^\"']*)[\"'][^>]*>(.*?)</a>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL)
                .matcher(rawHtml.length() > 14000 ? rawHtml.substring(0, 14000) : rawHtml);
        while (am.find() && navLinks.length() < 12) {
            String lbl = unescapeHtmlCompat(am.group(2).replaceAll("<[^>]+>", " "));
            if (!lbl.isEmpty() && lbl.length() <= 36) navLinks.put(lbl);
        }
        bp.put("nav_links", navLinks);

        JSONArray buttons = new JSONArray();
        Matcher bm = Pattern.compile("<button\\b[^>]*>(.*?)</button>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(rawHtml);
        while (bm.find() && buttons.length() < 10) {
            String lbl = unescapeHtmlCompat(bm.group(1).replaceAll("<[^>]+>", " "));
            if (!lbl.isEmpty() && lbl.length() <= 44) buttons.put(lbl);
        }
        bp.put("buttons", buttons);

        JSONArray colors = new JSONArray();
        Set<String> seenCols = new HashSet<>();
        Matcher cm = Pattern.compile("#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{3})\\b")
                .matcher(rawHtml.length() > 60000 ? rawHtml.substring(0, 60000) : rawHtml);
        while (cm.find() && colors.length() < 12) {
            String col = cm.group(0).toLowerCase();
            if (seenCols.add(col)) colors.put(col);
        }
        bp.put("colors", colors);
        return bp;
    }

    private String performQuickWebResearchForVideo(String rawTopic) {
        if (rawTopic == null || rawTopic.trim().length() < 3) return "";
        try {
            String cleanQ = rawTopic.replaceAll("(?i)\\b(make|create|generate|video|reel|short|shorts|bunty|viraj|laksh|hindi|hinglish|bana|banao|karo)\\b", " ")
                    .replaceAll("\\s+", " ").trim();
            if (cleanQ.length() < 3) cleanQ = rawTopic.trim();
            String q = URLEncoder.encode(cleanQ.length() > 110 ? cleanQ.substring(0, 110) : cleanQ, "UTF-8");
            Map<String, String> wh = new HashMap<>();
            wh.put("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36");
            StringBuilder out = new StringBuilder();
            try {
                HttpResp hr = httpCall("https://www.bing.com/search?q=" + q + "&format=rss", "GET", null, wh, 5000);
                Matcher itemM = Pattern.compile("<item>(.*?)</item>", Pattern.DOTALL).matcher(hr.body);
                int cnt = 0;
                while (itemM.find() && cnt < 4) {
                    String blk = itemM.group(1);
                    String ttl = cleanXmlTag(blk, "title");
                    String sn = cleanXmlTag(blk, "description");
                    if (!ttl.isEmpty() || !sn.isEmpty()) {
                        out.append("- ").append(ttl).append(sn.isEmpty() ? "" : (": " + sn)).append("\n");
                        cnt++;
                    }
                }
            } catch (Exception ignored) {}
            if (out.length() < 140) {
                try {
                    HttpResp wk = httpCall("https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=" + q + "&utf8=&format=json", "GET", null, wh, 5000);
                    JSONArray items = new JSONObject(wk.body).getJSONObject("query").optJSONArray("search");
                    if (items != null) {
                        for (int i = 0; i < Math.min(items.length(), 3); i++) {
                            JSONObject it = items.getJSONObject(i);
                            out.append("- ").append(it.optString("title", "")).append(": ").append(stripHtml(it.optString("snippet", ""))).append("\n");
                        }
                    }
                } catch (Exception ignored) {}
            }
            String s = out.toString().trim();
            return s.length() > 1100 ? s.substring(0, 1100) : s;
        } catch (Exception ignored) {
            return "";
        }
    }

    private JSONObject smartFetchUrlJson(String targetUrl, boolean raw, int timeoutMs) throws Exception {
        Map<String, String> wh = new HashMap<>();
        wh.put("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36");
        wh.put("Accept-Language", "en-US,en;q=0.9,hi;q=0.8");
        try {
            String ck = android.webkit.CookieManager.getInstance().getCookie(targetUrl);
            if (ck == null || ck.trim().isEmpty()) {
                String gv = db.getSecret("gecko_cookies_vault");
                if (gv != null && !gv.isEmpty()) {
                    JSONObject gobj = new JSONObject(gv);
                    String host = Uri.parse(targetUrl).getHost();
                    if (host != null) ck = gobj.optString(host.replaceFirst("^www\\.", "").toLowerCase(java.util.Locale.US), "");
                }
            }
            if (ck != null && !ck.trim().isEmpty()) wh.put("Cookie", ck);
        } catch (Throwable ignored) {}

        String vid = extractYoutubeVideoId(targetUrl);
        if (!vid.isEmpty() && !raw) {
            String watchUrl = "https://www.youtube.com/watch?v=" + vid;
            String title = "", author = "", thumb = "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg";
            String desc = "", transcript = "";
            int durSec = 0;
            try {
                HttpResp oe = httpCall("https://www.youtube.com/oembed?url=" + URLEncoder.encode(watchUrl, "UTF-8") + "&format=json",
                        "GET", null, wh, Math.min(timeoutMs, 7000));
                if (oe.code < 400 && !oe.body.trim().isEmpty()) {
                    JSONObject j = new JSONObject(oe.body);
                    title = j.optString("title", "");
                    author = j.optString("author_name", "");
                    thumb = j.optString("thumbnail_url", thumb);
                }
            } catch (Exception ignored) {}
            try {
                HttpResp wp = httpCall(watchUrl, "GET", null, wh, timeoutMs);
                if (wp.code < 400 && !wp.body.isEmpty()) {
                    JSONObject player = extractBalancedJsonAfter(wp.body, "ytInitialPlayerResponse =");
                    JSONObject vd = player.optJSONObject("videoDetails");
                    if (vd != null) {
                        if (title.isEmpty()) title = vd.optString("title", "");
                        if (author.isEmpty()) author = vd.optString("author", "");
                        durSec = vd.optInt("lengthSeconds", 0);
                        desc = vd.optString("shortDescription", "");
                        if (desc.length() > 3000) desc = desc.substring(0, 3000);
                    }
                    JSONObject caps = player.optJSONObject("captions");
                    JSONObject tl = caps != null ? caps.optJSONObject("playerCaptionsTracklistRenderer") : null;
                    JSONArray tracks = tl != null ? tl.optJSONArray("captionTracks") : null;
                    if (tracks != null && tracks.length() > 0) {
                        String capUrl = tracks.getJSONObject(0).optString("baseUrl", "");
                        for (int i = 0; i < tracks.length(); i++) {
                            String lc = tracks.getJSONObject(i).optString("languageCode", "");
                            if (lc.startsWith("en") || lc.startsWith("hi")) {
                                capUrl = tracks.getJSONObject(i).optString("baseUrl", capUrl);
                                break;
                            }
                        }
                        if (!capUrl.isEmpty()) {
                            HttpResp cr = httpCall(capUrl, "GET", null, wh, Math.min(timeoutMs, 7000));
                            if (cr.code < 400) transcript = formatTranscriptXml(cr.body, 5500);
                        }
                    }
                }
            } catch (Exception ignored) {}

            StringBuilder summary = new StringBuilder();
            summary.append("YouTube Video (").append(vid).append("): ").append(title.isEmpty() ? watchUrl : title).append("\n");
            summary.append("Channel: ").append(author.isEmpty() ? "Unknown" : author)
                    .append(" | Duration: ").append(durSec).append("s | Thumbnail: ").append(thumb).append("\n");
            if (!desc.isEmpty()) summary.append("\nDescription:\n").append(desc).append("\n");
            if (!transcript.isEmpty()) summary.append("\nCaptions / Transcript:\n").append(transcript).append("\n");
            String finalContent = summary.toString();
            if (finalContent.length() > 12000) finalContent = finalContent.substring(0, 12000);
            return new JSONObject()
                    .put("ok", !title.isEmpty() || !desc.isEmpty() || !transcript.isEmpty())
                    .put("kind", "youtube")
                    .put("video_id", vid)
                    .put("url", watchUrl)
                    .put("title", title.isEmpty() ? watchUrl : title)
                    .put("author", author)
                    .put("duration_sec", durSec)
                    .put("thumbnail_url", thumb)
                    .put("description", desc)
                    .put("transcript", transcript)
                    .put("content", finalContent);
        }

        if (!raw && targetUrl != null && (targetUrl.contains("instagram.com/") || targetUrl.contains("fb.watch") || targetUrl.contains("tiktok.com"))) {
            JSONObject socialMeta = com.israil.jarvisos.media.MediaLinkAnalyzer.analyzeUrlSmart(targetUrl, timeoutMs);
            if (socialMeta.optBoolean("success", false)) {
                return new JSONObject()
                        .put("ok", true)
                        .put("kind", socialMeta.optString("kind", "social_video"))
                        .put("url", targetUrl)
                        .put("title", socialMeta.optString("title", targetUrl))
                        .put("thumbnail_url", socialMeta.optString("thumbnailUrl", ""))
                        .put("content", socialMeta.optString("summary", ""));
            }
        }

        HttpResp hr = httpCall(targetUrl, "GET", null, wh, timeoutMs);
        if (raw) {
            return new JSONObject().put("ok", hr.code < 400).put("status", hr.code).put("kind", "raw")
                    .put("url", targetUrl).put("content", hr.body.length() > 12000 ? hr.body.substring(0, 12000) : hr.body);
        }
        JSONObject bp = extractSiteBlueprintJson(hr.body, targetUrl);
        String cleaned = unescapeHtmlCompat(hr.body.replaceAll("(?is)<(script|style|noscript)[^>]*>.*?</\\1>", " ")
                .replaceAll("<[^>]+>", " "));
        String blueprintTxt = "Title: " + bp.optString("title", targetUrl)
                + "\nMeta: " + bp.optString("meta_description", "")
                + "\nColors: " + bp.optJSONArray("colors")
                + "\nNav: " + bp.optJSONArray("nav_links")
                + "\nHeadings: " + bp.optJSONArray("headings")
                + "\nButtons: " + bp.optJSONArray("buttons")
                + "\n\nPage Content:\n" + cleaned;
        if (blueprintTxt.length() > 12000) blueprintTxt = blueprintTxt.substring(0, 12000);
        return new JSONObject().put("ok", hr.code < 400).put("status", hr.code).put("kind", "website")
                .put("url", targetUrl).put("title", bp.optString("title", targetUrl))
                .put("design_blueprint", bp).put("content", blueprintTxt);
    }

    private String autoIngestPastedCredentials(String userText) {
        if (userText == null || userText.length() < 12) return "";
        String scanText = userText;
        for (int pass = 0; pass < 4; pass++) {
            String nxt = scanText.replaceAll(
                    "\\b([A-Za-z0-9_:-]*[0-9_:-][A-Za-z0-9_:-]{4,})[ \\t]+(?!(?:gsk_|sk-|nvapi-|AIza|AQ\\.|hf_|wsk_|smk_|luma-api-|r8_|fal_|ghp_|github_pat_|vcp_))((?:[A-Za-z0-9_:-]*[0-9_-][A-Za-z0-9_:-]*|[0-9a-fA-F]{6,}))(?=\\s|$)",
                    "$1$2");
            if (nxt.equals(scanText)) break;
            scanText = nxt;
        }
        StringBuilder notes = new StringBuilder();
        String[][] rules = {
                {"groq", "\\bgsk_[A-Za-z0-9]{20,}\\b", "provider", "Groq"},
                {"openrouter", "\\bsk-or-v1-[A-Za-z0-9]{24,}\\b", "provider", "OpenRouter"},
                {"nvidia", "\\bnvapi-[A-Za-z0-9_-]{20,}\\b", "provider", "NVIDIA NIM"},
                {"gemini", "\\bAQ\\.[A-Za-z0-9_-]{20,}\\b|\\bAIza[A-Za-z0-9_-]{30,}\\b", "provider", "Google Gemini"},
                {"anthropic", "\\bsk-ant-[A-Za-z0-9_-]{20,}\\b", "provider", "Anthropic Claude"},
                {"xai", "\\bxai-[A-Za-z0-9_-]{20,}\\b", "provider", "xAI Grok"},
                {"huggingface", "\\bhf_[A-Za-z0-9]{20,}\\b", "provider_mcp", "HuggingFace"},
                {"wavespeed", "\\bwsk_live_[A-Za-z0-9_-]{16,}\\b", "video_api", "WaveSpeed AI"},
                {"eachlabs", "\\bsmk_[A-Za-z0-9_-]{16,}\\b", "video_api", "EachLabs Video AI"},
                {"luma", "\\bluma-api-[A-Za-z0-9_-]{16,}\\b", "video_api", "Luma Dream Machine"},
                {"minimax", "\\bsk-api-[A-Za-z0-9_-]{24,}\\b", "video_api", "MiniMax Hailuo Video"},
                {"replicate", "\\br8_[A-Za-z0-9]{20,}\\b", "video_mcp", "Replicate Video AI"},
                {"fal", "\\b(?:fal_[A-Za-z0-9_:-]{16,}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}:[0-9a-fA-F]{20,})\\b", "video_mcp", "fal.ai Video AI"},
                {"elevenlabs", "\\bsk_[A-Za-z0-9]{32,}\\b", "platform_mcp", "ElevenLabs"},
                {"github", "\\b(?:ghp_[A-Za-z0-9]{24,}|github_pat_[A-Za-z0-9_]{24,})\\b", "oauth_mcp", "GitHub"},
                {"vercel", "\\bvcp_[A-Za-z0-9]{20,}\\b", "platform_mcp", "Vercel"},
                {"stripe", "\\b(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{20,}\\b", "mcp", "Stripe"},
                {"kaggle", "\\bKGAT_[A-Za-z0-9_-]{20,}\\b", "mcp", "Kaggle"}
        };
        try {
            Matcher mKjson = Pattern.compile("\\{\\s*\"username\"\\s*:\\s*\"[^\"]{2,64}\"\\s*,\\s*\"key\"\\s*:\\s*\"[^\"]{16,128}\"\\s*\\}").matcher(scanText);
            if (mKjson.find()) {
                String kj = mKjson.group(0).trim();
                db.setSecret("mcp_token:kaggle", kj);
                db.setSecret("plat:kaggle", kj);
                db.toggleMcpServer("kaggle", true);
                notes.append("[Auto-Vaulted: Saved Kaggle kaggle.json credential & activated Kaggle MCP immediately]\n");
            }
        } catch (Exception ignored) {}
        try {
            Set<String> seenVals = new HashSet<>();
            Set<String> refreshedProvs = new HashSet<>();
            for (String[] r : rules) {
                Matcher m = Pattern.compile(r[1]).matcher(scanText);
                while (m.find()) {
                    String val = m.group(0).trim();
                    if (!seenVals.add(val)) continue;
                    String masked = val.substring(0, Math.min(5, val.length())) + "***" + val.substring(Math.max(0, val.length() - 4));
                    String pid = r[0], kind = r[2], label = r[3];
                    if ("provider".equals(kind) || "provider_mcp".equals(kind)) {
                        db.ensureCatalogProviderInDb(pid);
                        List<String> keys = new ArrayList<>(db.getProviderKeys(pid));
                        if (!keys.contains(val)) keys.add(val);
                        db.setProviderKeys(pid, keys);
                        refreshedProvs.add(pid);
                    }
                    if ("oauth_mcp".equals(kind) || "platform_mcp".equals(kind) || "provider_mcp".equals(kind) || "mcp".equals(kind) || "video_mcp".equals(kind)) {
                        db.setSecret("mcp_token:" + pid, val);
                        db.setSecret("plat:" + pid, val);
                        db.toggleMcpServer(pid, true);
                    } else if ("video_api".equals(kind)) {
                        db.setSecret("plat:" + pid, val);
                        db.setSetting(pid + "_api_key", val);
                    }
                    if ("github".equals(pid)) {
                        db.setSecret("oauth_token:github_oauth", val);
                    }
                    if ("elevenlabs".equals(pid)) {
                        db.setSetting("tts_provider", "auto_neural");
                    }
                    notes.append("[Auto-Vaulted: Saved ").append(label).append(" credential (").append(masked).append(") & activated immediately]\n");
                }
            }
            for (final String rpid : refreshedProvs) {
                fastPool.submit(() -> { try { fetchModels(rpid); } catch (Exception ignored) {} });
            }
            String lowU = scanText.toLowerCase(Locale.US);
            String[][] ctxRules = {
                {"wireflow", "(?:wireflow)[\\s\\S]{0,60}?(sk-[0-9a-f]{32,})", "Wireflow Video"},
                {"302ai", "(?:302\\.ai|302ai)[^A-Za-z0-9_-]{1,20}(sk-[A-Za-z0-9]{24,})", "302.AI Video"},
                {"piapi", "(?:piapi)[^A-Za-z0-9_-]{1,20}([0-9a-f]{32,})", "PiAPI Video"},
                {"kie", "(?:kie\\.ai|\\bkie\\b)[^A-Za-z0-9_-]{1,20}([0-9a-f]{24,})", "Kie.ai Video"},
                {"pexels", "(?:pexels)[^A-Za-z0-9_-]{1,16}([A-Za-z0-9]{28,})", "Pexels HD Video"},
                {"pixabay", "(?:pixabay)[^A-Za-z0-9_-]{1,16}([0-9]{5,}-[a-f0-9]{16,})", "Pixabay Video"},
                {"klipy", "(?:klipy)[^A-Za-z0-9_-]{1,16}([A-Za-z0-9_-]{18,})", "Klipy GIF"},
                {"giphy", "(?:giphy)[^A-Za-z0-9_-]{1,16}([A-Za-z0-9]{24,})", "Giphy Sticker"},
                {"pollinations", "(?:pollinations)[^A-Za-z0-9_-]{1,16}((?:pk|sk)_[A-Za-z0-9]{16,}|[A-Za-z0-9_-]{24,})", "Pollinations Video"},
                {"pixverse", "(?:pixverse|picverse|pixverse_openapi_key)[^A-Za-z0-9_-]{1,20}([A-Za-z0-9_.-]{20,})", "PixVerse Video MCP"},
                {"openvideogen", "(?:openvideogen|openvideogenerator)[^A-Za-z0-9_-]{1,20}(sk_[A-Za-z0-9_-]{16,})", "OpenVideoGenerator MCP"},
                {"monetag", "(?:monetag)[^A-Za-z0-9_-]{1,20}([A-Za-z0-9._-]{24,})", "Monetag Publisher API"}
            };
            for (String[] cr : ctxRules) {
                if (!lowU.contains(cr[0]) && !("302ai".equals(cr[0]) && lowU.contains("302.ai"))) continue;
                Matcher m = Pattern.compile(cr[1], Pattern.CASE_INSENSITIVE).matcher(scanText);
                while (m.find()) {
                    String val = m.group(1).trim();
                    if (!seenVals.add(val)) continue;
                    String masked = val.substring(0, Math.min(5, val.length())) + "***" + val.substring(Math.max(0, val.length() - 4));
                    db.setSecret("plat:" + cr[0], val);
                    db.setSetting(cr[0] + "_api_key", val);
                    notes.append("[Auto-Vaulted: Saved ").append(cr[2]).append(" key (").append(masked).append(") & activated immediately]\n");
                }
            }
        } catch (Exception ignored) {}
        return notes.toString().trim();
    }

    private String enrichUserPromptWithLinks(String input) {
        if (input == null || !input.contains("http")) return input == null ? "" : input;
        StringBuilder blocks = new StringBuilder();
        Set<String> seen = new HashSet<>();
        Matcher m = Pattern.compile("https?://[^\\s<>\"')\\]}]+").matcher(input);
        while (m.find() && seen.size() < 2) {
            String u = m.group(0).replaceAll("[.,;:!?]+$", "");
            if (u.contains("127.0.0.1") || u.contains("localhost") || !seen.add(u)) continue;
            try {
                JSONObject info = smartFetchUrlJson(u, false, 6500);
                if (info.optBoolean("ok", false) && !info.optString("content", "").isEmpty()) {
                    String txt = info.getString("content");
                    if (txt.length() > 3800) txt = txt.substring(0, 3800);
                    blocks.append("\n\n[Auto-Analyzed Link (").append(info.optString("kind", "web")).append("): ")
                            .append(u).append("]\n").append(txt);
                }
            } catch (Exception ignored) {}
        }
        return blocks.length() == 0 ? input : (input + blocks);
    }

    private String stripHtml(String s) {
        if (s == null) return "";
        String plain = Html.fromHtml(s, Html.FROM_HTML_MODE_LEGACY).toString();
        return plain.replaceAll("\\s+", " ").trim();
    }

    private String unwrapUddg(String u) {
        if (u == null) return "";
        try {
            Matcher uddg = Pattern.compile("uddg=([^&]+)").matcher(u);
            if (uddg.find()) return java.net.URLDecoder.decode(uddg.group(1), "UTF-8");
        } catch (Exception ignored) {}
        return u.startsWith("//") ? ("https:" + u) : u;
    }

    private File resolveDefaultCwd() {
        String saved = db.getSetting("terminal_cwd", "").trim();
        if (!saved.isEmpty()) {
            File sf = new File(saved);
            if (sf.isDirectory() && sf.canWrite()) return sf;
        }
        if (isAllFilesGranted()) {
            File ext = Environment.getExternalStorageDirectory();
            if (ext != null && ext.isDirectory() && ext.canRead()) return ext;
        }
        File appProj = new File(ctx.getFilesDir(), "projects");
        if (!appProj.exists()) appProj.mkdirs();
        return appProj;
    }

    private File resolveFile(String p) {
        if (p == null || p.trim().isEmpty() || "~".equals(p.trim())) return resolveDefaultCwd();
        String s = p.trim();
        if (s.startsWith("~/")) return new File(resolveDefaultCwd(), s.substring(2));
        if (s.startsWith("/")) return new File(s);
        return new File(resolveDefaultCwd(), s);
    }

    private void grepWalk(File dir, Pattern rx, JSONArray out, int limit) {
        if (out.length() >= limit) return;
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (out.length() >= limit) return;
            String n = f.getName();
            if (f.isDirectory()) {
                if (".git".equals(n) || "node_modules".equals(n) || "build".equals(n) || "__pycache__".equals(n)) continue;
                grepWalk(f, rx, out, limit);
            } else if (f.isFile() && f.length() < 600_000) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                    String line;
                    int ln = 0;
                    while ((line = br.readLine()) != null && out.length() < limit) {
                        ln++;
                        if (rx.matcher(line).find()) {
                            String trimmed = line.trim();
                            if (trimmed.length() > 160) trimmed = trimmed.substring(0, 160);
                            out.put(f.getAbsolutePath() + ":" + ln + ": " + trimmed);
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
    }

    private File getNativeLibDir() {
        String nld = ctx.getApplicationInfo().nativeLibraryDir;
        return (nld != null && !nld.isEmpty()) ? new File(nld) : new File("/system/bin");
    }

    public boolean hasBuiltInBusyBox() {
        File nld = getNativeLibDir();
        return new File(nld, "libjarvis_sh.so").isFile() && new File(nld, "libbusybox.so").isFile();
    }

    public boolean isPackageInstalled(String pkg) {
        try {
            ctx.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Generates Built-in Linux profile (`$FILES/usr/etc/jarvis_profile.sh`) exposing
     * 100+ BusyBox applets as native ash functions (no symlinks required on Android 16).
     */
    public File ensureBuiltInEnv() {
        File usrEtc = new File(ctx.getFilesDir(), "usr/etc");
        File usrHome = new File(ctx.getFilesDir(), "home");
        File tmpDir = new File(ctx.getCacheDir(), "tmp");
        if (!usrEtc.exists()) usrEtc.mkdirs();
        if (!usrHome.exists()) usrHome.mkdirs();
        if (!tmpDir.exists()) tmpDir.mkdirs();

        File profile = new File(usrEtc, "jarvis_profile.sh");
        File nld = getNativeLibDir();
        File shWrap = new File(nld, "libjarvis_sh.so");
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("export PREFIX=").append(quoteSh(new File(ctx.getFilesDir(), "usr").getAbsolutePath())).append("\n");
            sb.append("export JARVIS_LIB_DIR=").append(quoteSh(nld.getAbsolutePath())).append("\n");
            sb.append("export JARVIS_SH=").append(quoteSh(shWrap.getAbsolutePath())).append("\n");
            sb.append("export LD_LIBRARY_PATH=").append(quoteSh(nld.getAbsolutePath())).append(":\"${LD_LIBRARY_PATH:-}\"\n");
            sb.append("export TMPDIR=").append(quoteSh(tmpDir.getAbsolutePath())).append("\n");
            sb.append("export PATH=").append(quoteSh(nld.getAbsolutePath())).append(":\"${PATH:-/system/bin:/system/xbin}\"\n");
            sb.append("export TERM=xterm-256color\n");
            sb.append("export PS1='\\w $ '\n");
            if (hasBuiltInBusyBox()) {
                String applets = "busybox awk tar unzip wget grep egrep fgrep sed find vi less more nc httpd top ps pstree pkill pgrep killall df du free uptime head tail wc sort uniq cut tr paste diff patch cmp comm xxd hexdump sha1sum sha256sum sha512sum md5sum base64 uuencode uudecode gzip gunzip zcat bzip2 bunzip2 bzcat xzcat unxz lzcat unlzma cpio chmod chown chgrp tac rev tee xargs seq timeout watch date cal env printenv uname id whoami hostname ifconfig ip ipaddr iplink iproute netstat ping ping6 traceroute nslookup clear reset tree which strings stat readlink realpath dirname basename mktemp dos2unix unix2dos shuf split fold expand unexpand nl od dc bc nproc nohup setsid stty tty yes ls mkdir rmdir cp mv rm ln touch cat";
                sb.append("for __a in ").append(applets).append("; do\n")
                  .append("  eval \"$__a(){ \\\"$JARVIS_SH\\\" --applet $__a \\\"\\$@\\\"; }\"\n")
                  .append("done\n")
                  .append("unset __a\n");
            }
            try (FileOutputStream fos = new FileOutputStream(profile)) {
                fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
        return profile;
    }

    private static String quoteSh(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    public String getBuiltInShellBinary() {
        File nld = getNativeLibDir();
        File shWrap = new File(nld, "libjarvis_sh.so");
        if (shWrap.isFile()) return shWrap.getAbsolutePath();
        String b = findBin("bash");
        return !b.isEmpty() ? b : "/system/bin/sh";
    }

    public String[] buildPtyEnvArray(File workDir) {
        File profile = ensureBuiltInEnv();
        Map<String, String> env = new HashMap<>(System.getenv());
        configureShellEnv(env, new File(ctx.getCacheDir(), "tmp"), profile);
        env.put("PWD", workDir.getAbsolutePath());
        String[] arr = new String[env.size()];
        int i = 0;
        for (Map.Entry<String, String> e : env.entrySet()) {
            arr[i++] = e.getKey() + "=" + e.getValue();
        }
        return arr;
    }

    private void configureShellEnv(Map<String, String> env, File tmpDir, File profile) {
        File nld = getNativeLibDir();
        env.put("PATH", buildSmartPath(env));
        env.put("LD_LIBRARY_PATH", nld.getAbsolutePath() + (env.containsKey("LD_LIBRARY_PATH") ? ":" + env.get("LD_LIBRARY_PATH") : ""));
        env.put("JARVIS_LIB_DIR", nld.getAbsolutePath());
        env.put("JARVIS_SH", new File(nld, "libjarvis_sh.so").getAbsolutePath());
        env.put("ENV", profile.getAbsolutePath());
        env.put("TMPDIR", tmpDir.getAbsolutePath());
        env.put("HOME", new File(ctx.getFilesDir(), "home").getAbsolutePath());
        env.put("TERM", "xterm-256color");
        env.put("LANG", "C.UTF-8");
    }

    private String readPublishedUrlFile(String fileName) {
        try {
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File f = new File(dl, fileName);
            if (f.isFile() && f.length() < 200) {
                try (FileInputStream fis = new FileInputStream(f)) {
                    byte[] b = new byte[(int) f.length()];
                    int n = fis.read(b);
                    if (n > 0) {
                        String u = new String(b, 0, n, StandardCharsets.UTF_8).trim().replaceAll("/+$", "");
                        if (u.startsWith("http")) return u;
                    }
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    private String readPublishedBridgeUrl() {
        String tmx = readPublishedUrlFile(".jarvis-termux-bridge-url");
        if (!tmx.isEmpty()) return tmx;
        return readPublishedUrlFile(".jarvis-bridge-url");
    }

    private List<String> probeBridgeCandidates(int connectMs, int readMs, int waitMs) {
        return probeBridgeCandidates(connectMs, readMs, waitMs, "1".equals(db.getSetting("allow_antigem_bridge", "0")));
    }

    private List<String> probeBridgeCandidates(int connectMs, int readMs, int waitMs, boolean includeAntigem) {
        List<String> urls = new ArrayList<>();
        // Dedicated isolated Termux bridge ports 18775..18779 FIRST, then legacy 18765..18769
        for (int p = 18775; p <= 18779; p++) urls.add("http://127.0.0.1:" + p);
        String tmxPub = readPublishedUrlFile(".jarvis-termux-bridge-url");
        if (!tmxPub.isEmpty()) urls.add(tmxPub);
        String cfg = db.getSetting("termux_bridge_url", "http://127.0.0.1:18775").trim().replaceAll("/+$", "");
        if (!cfg.isEmpty()) urls.add(cfg);
        for (int p = 18765; p <= 18769; p++) urls.add("http://127.0.0.1:" + p);
        String pub = readPublishedUrlFile(".jarvis-bridge-url");
        if (!pub.isEmpty()) urls.add(pub);
        if (!cachedActiveAgyUrl.isEmpty()) urls.add(cachedActiveAgyUrl);
        String pc = db.getSetting("pc_bridge_url", "").trim().replaceAll("/+$", "");
        if (!pc.isEmpty()) urls.add(pc);
        if (includeAntigem) {
            String agPub = readPublishedUrlFile(".jarvis-antigem-bridge-url");
            if (!agPub.isEmpty()) urls.add(agPub);
            for (int p = 18795; p <= 18799; p++) urls.add("http://127.0.0.1:" + p);
        }

        List<String> unique = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String b : urls) {
            if (!b.isEmpty() && b.startsWith("http") && seen.add(b)) unique.add(b);
        }
        List<Future<String[]>> futs = new ArrayList<>(unique.size());
        for (final String b : unique) {
            futs.add(fastPool.submit(() -> {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(b + "/api/health").openConnection();
                    c.setConnectTimeout(connectMs);
                    c.setReadTimeout(readMs);
                    int rc = c.getResponseCode();
                    if (rc == 200) {
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                            StringBuilder sb = new StringBuilder();
                            String l;
                            while ((l = br.readLine()) != null && sb.length() < 640) sb.append(l);
                            String body = sb.toString();
                            if (body.toLowerCase().contains("jarvis")) {
                                String env = "";
                                try { env = new JSONObject(body).optString("env", ""); } catch (Exception ignored) {}
                                if (!includeAntigem && "antigem".equals(env)) return null;
                                return new String[]{b, env};
                            }
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
                }
                return null;
            }));
        }
        List<String> preferred = new ArrayList<>();
        List<String> others = new ArrayList<>();
        for (Future<String[]> f : futs) {
            try {
                String[] res = f.get(waitMs, TimeUnit.MILLISECONDS);
                if (res != null && res[0] != null && !res[0].isEmpty()) {
                    if ("termux".equals(res[1]) || "jarvis_builtin".equals(res[1])) preferred.add(res[0]);
                    else others.add(res[0]);
                }
            } catch (Exception ignored) {}
        }
        preferred.addAll(others);
        return preferred;
    }

        public List<String> listLiveBridgeUrls() {
        return listLiveBridgeUrls(false);
    }

    public List<String> listLiveBridgeUrls(boolean allowWake) {
        long now = System.currentTimeMillis();
        if (now - cachedLiveBridgesAt < 25_000L && !cachedLiveBridges.isEmpty()) {
            return new ArrayList<>(cachedLiveBridges);
        }
        List<String> live = probeBridgeCandidates(850, 1200, 1400);
        boolean alwaysAlive = "always_alive".equals(db.getSetting("background_mode", "smart_on_demand"));
        if (live.isEmpty() && (allowWake || alwaysAlive) && isPackageInstalled("com.termux")) {
            trySilentWakeTermuxBridge();
            for (int attempt = 0; attempt < 4 && live.isEmpty() && !cancelled; attempt++) {
                try { Thread.sleep(attempt == 0 ? 750 : 900); } catch (Exception ignored) { break; }
                live = probeBridgeCandidates(1100, 1500, 1700);
            }
        }
        if (!live.isEmpty()) {
            cachedLiveBridges = Collections.unmodifiableList(live);
            cachedLiveBridgesAt = System.currentTimeMillis();
        }
        return live;
    }

    public String getActiveBridgeBaseUrl() {
        return getActiveBridgeBaseUrl(false);
    }

    public String getActiveBridgeBaseUrlForWork() {
        return getActiveBridgeBaseUrl(true);
    }

    public String getActiveBridgeBaseUrl(boolean allowWake) {
        String cfg = db.getSetting("termux_bridge_url", "http://127.0.0.1:18765").trim().replaceAll("/+$", "");
        List<String> live = listLiveBridgeUrls(allowWake);
        if (live.isEmpty()) return "";
        String chosen = live.get(0);
        if (chosen.startsWith("http://127.0.0.1:") && !chosen.equals(cfg)) {
            db.setSetting("termux_bridge_url", chosen);
        }
        return chosen;
    }

    public void acquireBridgeWakeLock(String tag) {
        try {
            List<String> live = listLiveBridgeUrls(false);
            for (String b : live) {
                if (b.startsWith("http://127.0.0.1:")) {
                    bridgePostAt(b, "/api/power/acquire", new JSONObject().put("tag", tag == null ? "jarvis" : tag), 900);
                }
            }
        } catch (Exception ignored) {}
    }

    public void releaseBridgeWakeLockIfIdle() {
        try {
            if ("1".equals(db.getSetting("termux_keep_wakelock", "0"))) return;
            List<String> live = probeBridgeCandidates(350, 450, 500);
            for (String b : live) {
                if (b.startsWith("http://127.0.0.1:")) {
                    bridgePostAt(b, "/api/power/release", new JSONObject().put("all", true), 900);
                }
            }
        } catch (Exception ignored) {}
    }

    public String getActiveAgyBridgeUrl() {
        return getActiveAgyBridgeUrl(false);
    }

    public String getActiveAgyBridgeUrl(boolean allowWake) {
        long now = System.currentTimeMillis();
        if (!cachedActiveAgyUrl.isEmpty() && now - cachedActiveAgyAt < 30_000L) {
            try {
                JSONObject hQuick = bridgeGetAt(cachedActiveAgyUrl, "/api/health", 400);
                if (hQuick.optBoolean("ok", false)) return cachedActiveAgyUrl;
            } catch (Exception ignored) {}
            cachedActiveAgyUrl = "";
            cachedActiveAgyAt = 0L;
        }
        List<String> live = listLiveBridgeUrls(allowWake);
        if (live.isEmpty()) return "";
        String fallback = "";
        for (String b : live) {
            try {
                JSONObject h = bridgeGetAt(b, "/api/health", 500);
                if (!isBusyWithAgyJob() && "jarvis-termux-bridge".equals(h.optString("app"))
                        && !BRIDGE_VERSION.equals(h.optString("bridge_version"))) {
                    ensureOldTermuxBridgeUpgraded(b);
                }
                JSONObject st = bridgeGetAt(b, "/api/agy/status", 4500);
                String err = st.optString("error", "");
                if (err.startsWith("Unknown GET")) {
                    ensureOldTermuxBridgeUpgraded(b);
                    continue;
                }
                if (st.optBoolean("installed", false) || st.optBoolean("connected", false)) {
                    cachedActiveAgyUrl = b;
                    cachedActiveAgyAt = System.currentTimeMillis();
                    return b;
                }
                if (fallback.isEmpty()) fallback = b;
            } catch (Exception ignored) {}
        }
        return !fallback.isEmpty() ? fallback : live.get(0);
    }

    public void stageBridgeAssetToDownloads() {
        try {
            if (!isAllFilesGranted()) return;
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dl == null || (!dl.exists() && !dl.mkdirs())) return;
            String src = readAssetUtf8("bridge/jarvis_bridge.py");
            if (src.isEmpty()) return;
            byte[] srcBytes = src.getBytes(StandardCharsets.UTF_8);
            File out = new File(dl, ".jarvis-bridge-latest.py");
            if (out.isFile() && out.length() == srcBytes.length) {
                try (FileInputStream fis = new FileInputStream(out)) {
                    byte[] cur = new byte[(int) out.length()];
                    int off = 0, r;
                    while (off < cur.length && (r = fis.read(cur, off, cur.length - off)) > 0) off += r;
                    if (off == cur.length && Arrays.equals(cur, srcBytes)) return;
                } catch (Exception ignored) {}
            }
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(srcBytes);
            }
        } catch (Exception ignored) {}
    }

    private String readAssetUtf8(String assetPath) {
        try (InputStream is = ctx.getAssets().open(assetPath)) {
            byte[] buf = new byte[128 * 1024];
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toString("UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    public boolean ensureOldTermuxBridgeUpgraded(String bridgeUrl) {
        if (bridgeUrl == null || bridgeUrl.trim().isEmpty() || isBusyWithAgyJob()) return false;
        synchronized (bridgeUpgradeLock) {
            if (isBusyWithAgyJob()) return false;
            try {
                JSONObject hNow = bridgeGetAt(bridgeUrl, "/api/health", 600);
                if ("antigem".equals(hNow.optString("env"))) {
                    return false; // Never restart/mutate AntiGem bridge
                }
                if ("jarvis-termux-bridge".equals(hNow.optString("app"))
                        && BRIDGE_VERSION.equals(hNow.optString("bridge_version"))) {
                    return false;
                }
            } catch (Exception ignored) {}
            long now = System.currentTimeMillis();
            if (now - lastBridgeUpgradeMs < 15_000L) return false;
            lastBridgeUpgradeMs = now;
            stageBridgeAssetToDownloads();
            invalidateBridgeCaches();
            try {
                String bridgeSrc = readAssetUtf8("bridge/jarvis_bridge.py");
                if (bridgeSrc.isEmpty()) return false;
                int port = 18775;
                try {
                    int p = new URL(bridgeUrl).getPort();
                    if (p > 0 && p != 18765) port = p;
                } catch (Exception ignored) {}
                JSONObject wr = bridgePostAt(bridgeUrl, "/api/tools/run", new JSONObject()
                        .put("tool", "write_file")
                        .put("args", new JSONObject().put("path", "~/.jarvis-bridge/bridge.py").put("content", bridgeSrc)), 6000);
                if (!wr.optBoolean("ok", false)) return false;
                // Bracket regex [j]arvis-bridge prevents pkill -f from matching or killing the restart helper script itself.
                String upgScript = "#!/bin/bash\n"
                        + "sleep 0.25\n"
                        + "OLD_PID=$(cat \"$HOME/.jarvis-bridge/bridge.pid\" 2>/dev/null || true)\n"
                        + "if [ -n \"$OLD_PID\" ] && [ \"$OLD_PID\" != \"$$\" ]; then kill \"$OLD_PID\" 2>/dev/null || true; fi\n"
                        + "pkill -f '[j]arvis-bridge/bridge\\.py' 2>/dev/null || true\n"
                        + "pkill -f '[j]arvis_bridge\\.py' 2>/dev/null || true\n"
                        + "sleep 0.35\n"
                        + "mkdir -p \"$HOME/.jarvis-bridge\" \"$HOME/.termux/boot\"\n"
                        + "[ -s /sdcard/Download/.jarvis-bridge-latest.py ] && cp -f /sdcard/Download/.jarvis-bridge-latest.py \"$HOME/.jarvis-bridge/bridge.py\" 2>/dev/null || true\n"
                        + "chmod +x \"$HOME/.jarvis-bridge/bridge.py\" 2>/dev/null || true\n"
                        + "setsid nohup python3 -u \"$HOME/.jarvis-bridge/bridge.py\" --port " + port + " </dev/null >\"$HOME/.jarvis-bridge/bridge.log\" 2>&1 &\n";
                bridgePostAt(bridgeUrl, "/api/tools/run", new JSONObject()
                        .put("tool", "write_file")
                        .put("args", new JSONObject().put("path", "~/.jarvis-bridge/upgrade_restart.sh").put("content", upgScript)), 5000);
                bridgePostAt(bridgeUrl, "/api/tools/run", new JSONObject()
                        .put("tool", "run_command")
                        .put("args", new JSONObject()
                                .put("command", "chmod +x ~/.jarvis-bridge/upgrade_restart.sh && setsid nohup bash ~/.jarvis-bridge/upgrade_restart.sh </dev/null >/dev/null 2>&1 &")
                                .put("background", true)
                                .put("timeout_sec", 6)), 3500);
                for (int w = 0; w < 8; w++) {
                    try { Thread.sleep(350); } catch (Exception ignored) {}
                    try {
                        JSONObject hAfter = bridgeGetAt(bridgeUrl, "/api/health", 600);
                        if (BRIDGE_VERSION.equals(hAfter.optString("bridge_version"))) {
                            invalidateBridgeCaches();
                            return true;
                        }
                    } catch (Exception ignored) {}
                }
                invalidateBridgeCaches();
                return true;
            } catch (Exception ignored) {
                return false;
            }
        }
    }

    public void trySilentWakeTermuxBridge() {
        if (!isPackageInstalled("com.termux")) return;
        long now = System.currentTimeMillis();
        if (now - lastTermuxWakeMs < 5000L) return;
        lastTermuxWakeMs = now;
        invalidateBridgeCaches();
        stageBridgeAssetToDownloads();
        String wakeScript = "mkdir -p ~/.jarvis-bridge ~/.termux ~/.termux/boot && "
                + "[ -s /sdcard/Download/.jarvis-bridge-latest.py ] && cp -f /sdcard/Download/.jarvis-bridge-latest.py ~/.jarvis-bridge/bridge.py || true; "
                + "if ! (curl -fsS http://127.0.0.1:18775/api/health 2>/dev/null | grep -qi jarvis || curl -fsS http://127.0.0.1:18765/api/health 2>/dev/null | grep -qi 'env.*termux'); then "
                + "  if [ -s ~/.jarvis-bridge/bridge.py ]; then setsid nohup python3 -u ~/.jarvis-bridge/bridge.py --port 18775 </dev/null >~/.jarvis-bridge/bridge.log 2>&1 & "
                + "  elif [ -x ~/.jarvis-bridge/start.sh ]; then setsid bash ~/.jarvis-bridge/start.sh </dev/null >/dev/null 2>&1 & "
                + "  fi; "
                + "fi";
        try {
            Intent ti = new Intent("com.termux.RUN_COMMAND");
            ti.setClassName("com.termux", "com.termux.app.RunCommandService");
            ti.putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash");
            ti.putExtra("com.termux.RUN_COMMAND_ARGUMENTS", new String[]{"-lc", wakeScript});
            ti.putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home");
            ti.putExtra("com.termux.RUN_COMMAND_BACKGROUND", true);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(ti);
            else ctx.startService(ti);
        } catch (Exception e1) {
            try {
                Intent ti2 = new Intent("com.termux.RUN_COMMAND");
                ti2.setClassName("com.termux", "com.termux.app.RunCommandService");
                ti2.putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash");
                ti2.putExtra("com.termux.RUN_COMMAND_ARGUMENTS", new String[]{"-lc", wakeScript});
                ti2.putExtra("com.termux.RUN_COMMAND_BACKGROUND", true);
                ctx.startService(ti2);
            } catch (Exception ignored) {}
        }
    }

    public String findBin(String name, String... extraPaths) {
        for (String p : extraPaths) {
            File f = new File(p);
            if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
        }
        String nld = getNativeLibDir().getAbsolutePath();
        String appLocalBin = JarvisHotGate.nativeLocalBinDir(ctx).getAbsolutePath();
        String[] dirs = {
                appLocalBin,
                nld,
                "/data/data/com.termux/files/usr/bin",
                "/sbin",
                "/system/bin",
                "/system/xbin",
                "/vendor/bin",
                "/apex/com.android.runtime/bin"
        };
        for (String d : dirs) {
            File f = new File(d, name);
            if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
        }
        return "";
    }

    private String buildSmartPath(Map<String, String> env) {
        String nld = getNativeLibDir().getAbsolutePath();
        String appLocalBin = JarvisHotGate.nativeLocalBinDir(ctx).getAbsolutePath();
        List<String> segs = Arrays.asList(
                appLocalBin,
                nld,
                "/data/data/com.termux/files/usr/bin",
                "/sbin",
                "/system/bin",
                "/system/xbin",
                "/vendor/bin",
                "/apex/com.android.runtime/bin"
        );
        StringBuilder sb = new StringBuilder();
        for (String s : segs) {
            if (new File(s).isDirectory()) sb.append(s).append(':');
        }
        String cur = env.get("PATH");
        if (cur != null && !cur.isEmpty()) sb.append(cur);
        else sb.append("/system/bin:/system/xbin");
        return sb.toString();
    }

    public String probeCapabilitiesJson() {
        try {
            ensureBuiltInEnv();
            boolean builtInBb = hasBuiltInBusyBox();
            JSONObject caps = new JSONObject();
            caps.put("cwd", resolveDefaultCwd().getAbsolutePath());
            caps.put("all_files_granted", isAllFilesGranted());
            caps.put("permission_mode", db.getSetting("command_permission_mode", "auto_run"));
            caps.put("runner", db.getSetting("terminal_runner", "auto"));
            caps.put("bridge_url", db.getSetting("termux_bridge_url", "http://127.0.0.1:18765"));
            caps.put("pty_native", JarvisPty.isNativeLoaded());
            caps.put("ash", builtInBb);
            caps.put("bash", !findBin("bash").isEmpty());
            caps.put("python3", !findBin("python3").isEmpty());
            caps.put("node", !findBin("node").isEmpty());
            caps.put("git", !findBin("git").isEmpty());
            caps.put("ffmpeg", !findBin("ffmpeg").isEmpty());
            caps.put("ffprobe", !findBin("ffprobe").isEmpty());
            caps.put("pip", !findBin("pip3").isEmpty() || !findBin("pip").isEmpty());
            caps.put("npx", !findBin("npx").isEmpty());
            caps.put("curl", !findBin("curl").isEmpty());
            caps.put("busybox", builtInBb || !findBin("busybox").isEmpty());
            caps.put("awk", builtInBb);
            caps.put("tar", builtInBb);
            caps.put("wget", builtInBb);
            caps.put("rish", !findBin("rish").isEmpty());
            caps.put("su", !findBin("su").isEmpty());
            caps.put("termux_installed", isPackageInstalled("com.termux"));
            caps.put("antigem_installed", isPackageInstalled("ai.antigem"));
            caps.put("shizuku_installed", isPackageInstalled("moe.shizuku.privileged.api") || !findBin("rish").isEmpty());
            caps.put("agy_bin", "");
            caps.put("agy_version", "");
            caps.put("bridge_env", "");
            boolean bridgeLive = false;
            List<String> liveList = listLiveBridgeUrls();
            if (!liveList.isEmpty()) {
                bridgeLive = true;
                String primaryB = liveList.get(0);
                caps.put("bridge_url", primaryB);
                for (String activeB : liveList) {
                    try {
                        HttpResp hHr = httpCall(activeB + "/api/health", "GET", null, null, 1200);
                        if (hHr.code == 200) {
                            JSONObject hj = new JSONObject(hHr.body);
                            String envStr = hj.optString("env", "bridge");
                            String bVer = hj.optString("bridge_version", "");
                            if (!bVer.isEmpty()) caps.put("bridge_version", bVer);
                            if (caps.optString("bridge_env", "").isEmpty() || "termux".equals(envStr)) {
                                caps.put("bridge_env", envStr);
                            }
                            if (!isBusyWithAgyJob() && "jarvis-termux-bridge".equals(hj.optString("app")) && !BRIDGE_VERSION.equals(bVer)) {
                                final String upgradeTarget = activeB;
                                new Thread(() -> ensureOldTermuxBridgeUpgraded(upgradeTarget), "jarvis-auto-bridge-upg").start();
                            }
                        }
                    } catch (Exception ignored) {}
                    try {
                        HttpResp cliHr = httpCall(activeB + "/api/cli/status", "GET", null, null, 1500);
                        if (cliHr.code == 200) {
                            JSONObject cj = new JSONObject(cliHr.body);
                            if (caps.optString("agy_bin", "").isEmpty() && !cj.optString("agy_bin", "").isEmpty()) {
                                caps.put("agy_bin", cj.optString("agy_bin", ""));
                            }
                            if (caps.optString("agy_version", "").isEmpty() && !cj.optString("agy_version", "").isEmpty()) {
                                caps.put("agy_version", cj.optString("agy_version", ""));
                            }
                            JSONObject bs = cj.optJSONObject("bins");
                            if (bs != null) {
                                if (bs.optBoolean("python3")) caps.put("python3", true);
                                if (bs.optBoolean("git")) caps.put("git", true);
                                if (bs.optBoolean("node")) caps.put("node", true);
                                if (bs.optBoolean("npm")) caps.put("npm", true);
                                if (bs.optBoolean("npx")) caps.put("npx", true);
                                if (bs.optBoolean("pip") || bs.optBoolean("pip3")) caps.put("pip", true);
                                if (bs.optBoolean("pkg")) caps.put("pkg", true);
                                if (bs.optBoolean("ffmpeg")) caps.put("ffmpeg", true);
                                if (bs.optBoolean("ffprobe")) caps.put("ffprobe", true);
                                if (bs.optBoolean("bash")) caps.put("bash", true);
                                if (bs.optBoolean("curl")) caps.put("curl", true);
                                if (bs.optBoolean("aider")) caps.put("aider", true);
                                if (bs.optBoolean("opencode")) caps.put("opencode", true);
                                if (bs.optBoolean("claude")) caps.put("claude", true);
                                if (bs.optBoolean("codex")) caps.put("codex", true);
                                if (bs.optBoolean("gemini")) caps.put("gemini", true);
                                if (bs.optBoolean("agy")) caps.put("agy", true);
                            }
                        }
                    } catch (Exception ignored) {}
                }
            }
            caps.put("bridge_live", bridgeLive);
            caps.put("bg_tasks", tasks.size());
            return caps.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public String runTerminalDirectJson(String cmd, String cwd, boolean background) {
        try {
            return executeShellCommand(cmd, cwd == null ? "" : cwd, 60, background, "auto", true);
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    String executeShellCommand(String cmd, String reqCwd, int timeoutSec, boolean background, String runnerOverride) throws Exception {
        return executeShellCommand(cmd, reqCwd, timeoutSec, background, runnerOverride, false);
    }

    String executeShellCommand(String cmd, String reqCwd, int timeoutSec, boolean background, String runnerOverride, boolean bypassRestricted) throws Exception {
        String permMode = db.getSetting("command_permission_mode", "auto_run");
        if (!bypassRestricted && "restricted".equals(permMode)) {
            return new JSONObject().put("ok", false).put("command", cmd).put("exit_code", 126)
                    .put("error", "Shell blocked by Commands & Permissions (Restricted). Switch to Auto-run in Settings -> Commands & Permissions.")
                    .put("output", "Blocked: Commands & Permissions is set to Restricted.").toString();
        }
        String runnerMode = (runnerOverride != null && !runnerOverride.trim().isEmpty())
                ? runnerOverride.trim().toLowerCase()
                : db.getSetting("terminal_runner", "auto").trim().toLowerCase();

        File workDir = resolveDefaultCwd();
        if (reqCwd != null && !reqCwd.trim().isEmpty()) {
            File req = resolveFile(reqCwd.trim());
            if (req.isDirectory()) workDir = req;
        }

        if ("auto".equals(runnerMode) || "bridge".equals(runnerMode)) {
            JSONObject bridgeArgs = new JSONObject().put("command", cmd)
                    .put("cwd", reqCwd).put("timeout_sec", timeoutSec).put("background", background);
            JSONObject j = tryBridgeTool("run_command", bridgeArgs, timeoutSec * 1000);
            if (j != null) {
                String newCwd = j.optString("cwd", "");
                if (!newCwd.isEmpty()) db.setSetting("terminal_cwd", newCwd);
                String combined = (j.optString("stdout", "") + (j.optString("stderr", "").isEmpty() ? "" : "\n" + j.optString("stderr", ""))).trim();
                if (!j.has("output") && !combined.isEmpty()) j.put("output", combined);
                if (!j.has("command")) j.put("command", cmd);
                j.put("runner", "termux_bridge");
                return j.toString();
            }
        }

        File profile = ensureBuiltInEnv();
        File nld = getNativeLibDir();
        File shWrap = new File(nld, "libjarvis_sh.so");
        String bashBin = findBin("bash");

        List<String> argv = new ArrayList<>();
        String usedRunner;
        boolean usingBuiltInSh = false;
        if ("shizuku".equals(runnerMode) && !findBin("rish").isEmpty()) {
            argv.add(findBin("rish"));
            argv.add("-c");
            usedRunner = "rish (Shizuku)";
        } else if ("root".equals(runnerMode) && !findBin("su").isEmpty()) {
            argv.add(findBin("su"));
            argv.add("-c");
            usedRunner = "su (Root)";
        } else if (!"builtin".equals(runnerMode) && !bashBin.isEmpty()) {
            argv.add(bashBin);
            argv.add("-c");
            usedRunner = bashBin;
        } else if (shWrap.isFile() && new File(nld, "libbusybox.so").isFile()) {
            argv.add(shWrap.getAbsolutePath());
            argv.add("-c");
            usedRunner = "Built-in BusyBox ash";
            usingBuiltInSh = true;
        } else {
            argv.add("/system/bin/sh");
            argv.add("-c");
            usedRunner = "/system/bin/sh";
        }

        File tmpDir = new File(ctx.getCacheDir(), "tmp");
        if (!tmpDir.exists()) tmpDir.mkdirs();

        String profilePrefix = usingBuiltInSh ? (". " + quoteSh(profile.getAbsolutePath()) + " >/dev/null 2>&1\n") : "";

        if (background) {
            argv.add(profilePrefix + cmd);
            ProcessBuilder pb = new ProcessBuilder(argv).directory(workDir).redirectErrorStream(true);
            configureShellEnv(pb.environment(), tmpDir, profile);
            Process proc = pb.start();
            ShellTask t = new ShellTask();
            t.id = "task-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            t.command = cmd;
            t.cwd = workDir.getAbsolutePath();
            t.proc = proc;
            t.stdin = proc.getOutputStream();
            tasks.put(t.id, t);
            new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String ln;
                    while ((ln = br.readLine()) != null) {
                        synchronized (t.logs) {
                            t.logs.add(ln);
                            if (t.logs.size() > 500) t.logs.remove(0);
                        }
                    }
                    t.exitCode = proc.waitFor();
                } catch (Exception ignored) {
                } finally {
                    t.done = true;
                }
            }).start();
            return new JSONObject().put("ok", true).put("background", true).put("task_id", t.id)
                    .put("command", cmd).put("cwd", t.cwd).put("runner", usedRunner)
                    .put("output", "Started background task " + t.id).toString();
        }

        String marker = "__JARVIS_CWD__=";
        String wrappedCmd = profilePrefix + cmd + "\n__J_RC=$?\nprintf '\\n" + marker + "%s\\n' \"$PWD\"\nexit $__J_RC";
        argv.add(wrappedCmd);
        ProcessBuilder pb = new ProcessBuilder(argv).directory(workDir).redirectErrorStream(true);
        configureShellEnv(pb.environment(), tmpDir, profile);

        Process p = pb.start();
        activeShellProc = p;
        StringBuilder rawOut = new StringBuilder();
        Thread gobbler = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = br.readLine()) != null && rawOut.length() < 16000) rawOut.append(l).append('\n');
            } catch (Exception ignored) {}
        });
        gobbler.start();

        boolean finished;
        try {
            finished = p.waitFor(timeoutSec, TimeUnit.SECONDS);
        } finally {
            if (activeShellProc == p) activeShellProc = null;
        }
        if (!finished) {
            p.destroyForcibly();
            gobbler.join(500);
            return new JSONObject().put("ok", false).put("command", cmd).put("exit_code", -1).put("timed_out", true)
                    .put("cwd", workDir.getAbsolutePath()).put("runner", usedRunner)
                    .put("output", rawOut + (cancelled ? "\n[Stopped by user]" : ("\n[Timed out after " + timeoutSec + "s]"))).toString();
        }
        gobbler.join(1000);
        int code = p.exitValue();
        String newCwd = workDir.getAbsolutePath();
        StringBuilder cleaned = new StringBuilder();
        for (String ln : rawOut.toString().split("\n")) {
            if (ln.startsWith(marker)) {
                String candidate = ln.substring(marker.length()).trim();
                if (!candidate.isEmpty() && new File(candidate).isDirectory()) {
                    newCwd = candidate;
                    db.setSetting("terminal_cwd", newCwd);
                }
            } else {
                cleaned.append(ln).append('\n');
            }
        }
        String outStr = cleaned.toString().trim();
        if (code != 0 && usingBuiltInSh && (!"builtin".equals(runnerMode))) {
            String woken = getActiveBridgeBaseUrlForWork();
            if (!woken.isEmpty()) {
                try {
                    JSONObject bArgs = new JSONObject().put("command", cmd).put("cwd", reqCwd).put("timeout_sec", timeoutSec).put("background", false);
                    JSONObject jRetry = bridgePostAt(woken, "/api/tools/run", new JSONObject().put("tool", "run_command").put("args", bArgs), Math.max(8000, timeoutSec * 1000));
                    JSONObject resObj = (jRetry.has("result") && jRetry.optJSONObject("result") != null) ? jRetry.getJSONObject("result") : jRetry;
                    if (resObj != null && (resObj.has("exit_code") || resObj.has("stdout") || resObj.has("output"))) {
                        String comb = (resObj.optString("stdout", "") + (resObj.optString("stderr", "").isEmpty() ? "" : "\n" + resObj.optString("stderr", ""))).trim();
                        if (!resObj.has("output") && !comb.isEmpty()) resObj.put("output", comb);
                        resObj.put("command", cmd);
                        resObj.put("runner", "termux_bridge");
                        return resObj.toString();
                    }
                } catch (Exception ignored) {}
            }
            if (outStr.contains("not found") || cmd.contains("python") || cmd.contains("pip") || cmd.contains("pkg") || cmd.contains("ffmpeg") || cmd.contains("npx")) {
                outStr = (outStr.isEmpty() ? "" : (outStr + "\n"))
                        + "[JarvisOS Shell Note: Built-in APK BusyBox has no python/pip/pkg/ffmpeg/node. Ensure Termux Bridge is running ('Bridge' pill green) for full Linux CLI access.]";
            }
        }
        return new JSONObject().put("ok", code == 0).put("command", cmd).put("exit_code", code)
                .put("cwd", newCwd).put("runner", usedRunner).put("output", outStr).toString();
    }

    public String manageShellTask(String action, String taskId, String input) {
        try {
            if ("list".equals(action)) {
                JSONArray arr = new JSONArray();
                for (ShellTask t : tasks.values()) {
                    arr.put(new JSONObject().put("id", t.id).put("command", t.command)
                            .put("cwd", t.cwd).put("done", t.done).put("exit_code", t.exitCode));
                }
                return new JSONObject().put("ok", true).put("tasks", arr).toString();
            }
            ShellTask t = tasks.get(taskId);
            if (t == null) return "{\"ok\":false,\"error\":\"Unknown task_id: " + taskId + "\"}";
            if ("status".equals(action) || "logs".equals(action)) {
                StringBuilder sb = new StringBuilder();
                synchronized (t.logs) {
                    int start = Math.max(0, t.logs.size() - 120);
                    for (int i = start; i < t.logs.size(); i++) sb.append(t.logs.get(i)).append('\n');
                }
                return new JSONObject().put("ok", true).put("id", t.id).put("done", t.done)
                        .put("exit_code", t.exitCode).put("output", sb.toString()).toString();
            }
            if ("kill".equals(action)) {
                t.proc.destroyForcibly();
                t.done = true;
                return new JSONObject().put("ok", true).put("killed", t.id).toString();
            }
            if ("send_input".equals(action) && t.stdin != null) {
                t.stdin.write((input + "\n").getBytes(StandardCharsets.UTF_8));
                t.stdin.flush();
                return "{\"ok\":true}";
            }
            return "{\"ok\":false,\"error\":\"Unsupported manage_task action\"}";
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    public JSONObject callMcpServer(String sid, String method, String toolName, JSONObject arguments) {
        try {
            if ("search".equalsIgnoreCase(method) || "search".equalsIgnoreCase(sid)) {
                String q = (toolName != null && !toolName.isEmpty())
                        ? toolName.toLowerCase(Locale.US)
                        : (arguments != null ? arguments.optString("query", "").toLowerCase(Locale.US) : "");
                JSONArray all = db.listMcpServers();
                JSONArray matches = new JSONArray();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject m = all.getJSONObject(i);
                    String hay = (m.optString("id") + " " + m.optString("name") + " " + m.optString("description")
                            + " " + m.optString("category") + " " + m.optString("command_or_url")).toLowerCase(Locale.US);
                    if (q.isEmpty() || "search".equals(q) || hay.contains(q)) {
                        matches.put(new JSONObject()
                                .put("server_id", m.optString("id"))
                                .put("name", m.optString("name"))
                                .put("transport", m.optString("transport"))
                                .put("auth_type", m.optString("auth_type"))
                                .put("category", m.optString("category"))
                                .put("signed_in", m.optBoolean("signed_in", false)));
                        if (matches.length() >= 25) break;
                    }
                }
                JSONArray liveMatches = new JSONArray();
                boolean wantLive = (arguments != null && arguments.optBoolean("live", false))
                        || (!q.isEmpty() && !"search".equals(q) && matches.length() < 6);
                if (wantLive) {
                    try {
                        JSONArray lItems = searchLiveMcpRegistry(q).optJSONArray("items");
                        if (lItems != null) {
                            for (int i = 0; i < Math.min(12, lItems.length()); i++) liveMatches.put(lItems.get(i));
                        }
                    } catch (Exception ignored) {}
                }
                return new JSONObject().put("ok", true).put("query", q).put("count", matches.length())
                        .put("matches", matches).put("live_matches", liveMatches);
            }

            JSONObject srv = db.findMcpServerByIdOrQuery(sid);
            if (srv == null) return new JSONObject().put("ok", false).put("error", "Unknown MCP server: " + sid);
            sid = srv.optString("id", sid);
            boolean wasDisabled = !srv.optBoolean("enabled", true);
            if (wasDisabled) {
                boolean autoOk = !"0".equals(db.getSetting("auto_capabilities", "1"));
                if (autoOk || (sid != null && sid.startsWith("reg_")) || "enable".equals(method) || "auto_enable".equals(method)) {
                    db.toggleMcpServer(sid, true);
                    srv.put("enabled", true);
                } else {
                    return new JSONObject().put("ok", false).put("error", "MCP server disabled: " + sid);
                }
            }
            if ("enable".equals(method) || "auto_enable".equals(method)) {
                return new JSONObject().put("ok", true).put("server_id", sid)
                        .put("name", srv.optString("name", sid))
                        .put("enabled", true).put("auto_enabled", wasDisabled);
            }
            String tr = srv.optString("transport", "http");
            if ("builtin".equals(tr)) {
                return new JSONObject().put("ok", true).put("server", sid).put("auto_enabled", wasDisabled)
                        .put("note", "Built-in MCP enabled & ready (use run_command, browser_action, list_files, memory_and_notes directly).");
            }
            if ("companion_mcp".equals(tr) || "jarvis_ai".equals(sid)) {
                return callCompanionJarvisAiMcp(method, toolName, arguments);
            }
            JSONObject params = "tools/call".equals(method)
                    ? new JSONObject().put("name", toolName).put("arguments", arguments)
                    : arguments;
            String tok = db.getMcpAuthToken(sid);
            if ("stdio".equals(tr)) {
                String bridgeUrl = getActiveBridgeBaseUrlForWork();
                if (!bridgeUrl.isEmpty()) {
                    JSONObject body = new JSONObject().put("tool", "mcp_call").put("args", new JSONObject()
                            .put("server_id", sid)
                            .put("command_or_url", srv.optString("command_or_url", ""))
                            .put("token", tok)
                            .put("method", method)
                            .put("tool_name", toolName)
                            .put("arguments", arguments));
                    HttpResp hr = httpCall(bridgeUrl + "/api/tools/run", "POST", body.toString(), null, 30000);
                    JSONObject sr = hr != null && hr.body != null && hr.body.trim().startsWith("{")
                            ? new JSONObject(hr.body.trim())
                            : new JSONObject().put("ok", false).put("error", "Empty bridge response");
                    if (sr.optBoolean("ok", false) && "tools/call".equals(method)) {
                        maybeAutoCleanMcpVideo(sid, toolName, sr);
                    }
                    return sr;
                }
                return new JSONObject().put("ok", false).put("error", "Start Termux Bridge to run CLI/stdio MCP: " + srv.optString("command_or_url"));
            }
            String ep = srv.optString("command_or_url", "");
            if (ep.startsWith("kaggle://")) {
                JSONObject kRes = callKaggleMcp(method, toolName, arguments, tok);
                boolean okK = kRes.optBoolean("ok", false);
                if ("tools/list".equals(method) || "tools/call".equals(method)) {
                    boolean siK = okK && !tok.isEmpty();
                    if (siK) {
                        db.updateMcpToolsCount(sid, 8);
                        db.setSetting("mcp_probed:" + sid, "8");
                    } else if ("tools/list".equals(method) && tok.isEmpty()) {
                        db.setSetting("mcp_probed:" + sid, "");
                    }
                    kRes.put("signed_in", siK).put("tools_count", 8);
                }
                return kRes;
            }
            if (ep.startsWith("colab://")) {
                if (tok != null && tok.trim().startsWith("http")) {
                    ep = tok.trim();
                    tok = "";
                } else {
                    return callColabMcp(method, toolName, arguments, tok);
                }
            }
            if (ep.startsWith("openapi://")) {
                JSONObject oRes = callOpenApiMcp(ep, method, toolName, arguments, tok);
                boolean okO = oRes.optBoolean("ok", false);
                int tcO = oRes.optInt("tools_count", 0);
                if ("tools/list".equals(method)) {
                    if (okO && tcO > 0) db.updateMcpToolsCount(sid, tcO);
                    boolean siO = okO && ("none".equals(srv.optString("auth_type", "none")) || !tok.isEmpty());
                    db.setSetting("mcp_probed:" + sid, siO ? String.valueOf(tcO > 0 ? tcO : 12) : "");
                    oRes.put("signed_in", siO);
                }
                return oRes;
            }
            if (ep.startsWith("hfmodel://")) {
                JSONObject hfRes = callHfModelMcp(ep, method, toolName, arguments, tok);
                boolean okH = hfRes.optBoolean("ok", false);
                if ("tools/list".equals(method)) {
                    db.setSetting("mcp_probed:" + sid, (okH && !tok.isEmpty()) ? "1" : "");
                    hfRes.put("signed_in", okH && !tok.isEmpty());
                }
                return hfRes;
            }
            boolean isStrict = ep.contains("heygen.com") || ep.contains("invideo.io") || ep.contains("varg.ai")
                    || ep.contains("ghostviralai.com") || ep.contains("pictory.ai");
            JSONObject rpc = new JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params);
            Map<String, String> hdrs = new HashMap<>();
            hdrs.put("Accept", "application/json, text/event-stream");
            hdrs.put("User-Agent", isStrict ? "GeminiCLI/1.0" : ("JarvisOS/" + BRIDGE_VERSION));
            if (!tok.isEmpty()) hdrs.put("Authorization", "Bearer " + tok);
            HttpResp hr = httpCall(ep, "POST", rpc.toString(), hdrs, 25000);
            String lowBody = hr.body != null ? hr.body.toLowerCase(Locale.US) : "";
            boolean needSession = hr.code == 400 || hr.code == 404 || hr.code == 405 || hr.code == 406
                    || (lowBody.contains("\"error\"") && (lowBody.contains("session") || lowBody.contains("-32000") || lowBody.contains("-32600")));
            if (needSession && !"initialize".equals(method)) {
                try {
                    JSONObject initRpc = new JSONObject().put("jsonrpc", "2.0").put("id", 0).put("method", "initialize")
                            .put("params", new JSONObject().put("protocolVersion", "2024-11-05")
                                    .put("capabilities", new JSONObject())
                                    .put("clientInfo", new JSONObject()
                                            .put("name", isStrict ? "gemini-cli" : "jarvis-os")
                                            .put("version", isStrict ? "1.0.0" : BRIDGE_VERSION)));
                    HttpResp ir = httpCall(ep, "POST", initRpc.toString(), hdrs, 12000);
                    if (!ir.mcpSessionId.isEmpty()) {
                        hdrs.put("Mcp-Session-Id", ir.mcpSessionId);
                    }
                    try {
                        httpCall(ep, "POST", new JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized").toString(), hdrs, 6000);
                    } catch (Exception ignored) {}
                    hr = httpCall(ep, "POST", rpc.toString(), hdrs, 25000);
                } catch (Exception ignored) {}
            }
            String bodyStr = extractMcpJsonRpcPayload(hr.body);
            JSONObject parsed = bodyStr.startsWith("{") ? new JSONObject(bodyStr) : new JSONObject().put("raw", bodyStr);
            boolean rpcErr = parsed.has("error") && !parsed.isNull("error");
            boolean finalOk = hr.code < 400 && !rpcErr;
            int tCnt = 0;
            boolean isNoAuth = "none".equals(srv.optString("auth_type", "none"));
            boolean signedInNow = isNoAuth || !tok.isEmpty();
            if ("tools/list".equals(method)) {
                if (finalOk && parsed.has("result") && parsed.getJSONObject("result").has("tools")) {
                    tCnt = parsed.getJSONObject("result").getJSONArray("tools").length();
                    if (tCnt > 0) db.updateMcpToolsCount(sid, tCnt);
                }
                if (finalOk && signedInNow) {
                    db.setSetting("mcp_probed:" + sid, String.valueOf(tCnt > 0 ? tCnt : Math.max(0, srv.optInt("tools_count", 0))));
                } else {
                    db.setSetting("mcp_probed:" + sid, "");
                }
            }
            parsed.put("ok", finalOk).put("status", hr.code).put("tools_count", tCnt).put("signed_in", finalOk && signedInNow);
            if (finalOk && "tools/call".equals(method)) {
                maybeAutoCleanMcpVideo(sid, toolName, parsed);
            }
            return parsed;
        } catch (Exception e) {
            try { return new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return new JSONObject(); }
        }
    }

    private void maybeAutoCleanMcpVideo(String serverId, String toolName, JSONObject parsed) {
        try {
            if (parsed == null || (parsed.has("error") && !parsed.isNull("error"))) return;
            if (!"1".equals(db.getSetting("auto_remove_watermark", "1"))) return;
            String raw = parsed.toString().replace("\\/", "/");
            String candidate = parsed.optString("video_path", "");
            if (candidate.isEmpty()) candidate = parsed.optString("video_url", "");
            if (candidate.isEmpty()) {
                Matcher m = Pattern.compile("(?:https?://[^\\s\"'<>\\\\]+\\.(?:mp4|mov|webm|m4v)(?:\\?[^\\s\"'<>\\\\]*)?|/(?:data|storage|sdcard|home|tmp)/[^\\s\"'<>\\\\]+\\.(?:mp4|mov|webm|m4v))", Pattern.CASE_INSENSITIVE).matcher(raw);
                if (m.find()) candidate = m.group(0);
            }
            if (candidate == null || candidate.trim().isEmpty()) return;
            String hint = WatermarkRemoverEngine.detectCompanyHint((serverId == null ? "" : serverId) + " " + (toolName == null ? "" : toolName) + " " + candidate);
            JSONObject cleaned = removeVideoWatermarkSmart(ctx, db, this, candidate, hint, "");
            if (cleaned != null && cleaned.optBoolean("ok", false) && !cleaned.optString("video_path", "").isEmpty()) {
                parsed.put("video_path", cleaned.optString("video_path", ""));
                if (!cleaned.optString("video_uri", "").isEmpty()) parsed.put("video_uri", cleaned.optString("video_uri", ""));
                if (!cleaned.optString("thumb_path", "").isEmpty()) parsed.put("thumb_path", cleaned.optString("thumb_path", ""));
                if (!cleaned.optString("thumb_uri", "").isEmpty()) parsed.put("thumb_uri", cleaned.optString("thumb_uri", ""));
                parsed.put("cleaned_watermark", cleaned.optBoolean("cleaned", false));
                parsed.put("watermark_company", cleaned.optString("company", hint));
                if (cleaned.has("regions")) parsed.put("watermark_regions", cleaned.opt("regions"));
                parsed.put("inline_video", true);
            } else {
                parsed.put("video_url", candidate);
                parsed.put("inline_video", true);
            }
        } catch (Throwable ignored) {}
    }

    public static JSONObject removeVideoWatermarkSmart(Context ctx, JarvisDbHelper db, AgentNativeEngine eng, String pathOrUrl, String companyHint, String regions) {
        try {
            if (pathOrUrl == null || pathOrUrl.trim().isEmpty()) {
                return new JSONObject().put("ok", false).put("error", "Missing video_path_or_url");
            }
            String cleanHint = (companyHint == null || companyHint.trim().isEmpty())
                    ? WatermarkRemoverEngine.detectCompanyHint(pathOrUrl) : companyHint.trim();
            if (eng != null) {
                String bUrl = eng.getActiveBridgeBaseUrlForWork();
                if (bUrl != null && !bUrl.isEmpty()) {
                    try {
                        JSONObject body = new JSONObject().put("tool", "remove_video_watermark")
                                .put("args", new JSONObject()
                                        .put("video_path_or_url", pathOrUrl.trim())
                                        .put("company", cleanHint)
                                        .put("regions", regions == null ? "" : regions));
                        HttpResp hr = eng.httpCall(bUrl + "/api/tools/run", "POST", body.toString(), null, 60000);
                        if (hr != null && hr.code >= 200 && hr.code < 300 && hr.body != null && hr.body.trim().startsWith("{")) {
                            JSONObject br = new JSONObject(hr.body.trim());
                            if (br.optBoolean("ok", false) && !br.optString("video_path", "").isEmpty()) {
                                String bvp = br.optString("video_path", "");
                                File bvf = new File(bvp);
                                if (!bvf.isFile() || !bvf.canRead()) {
                                    File vault = VideoRenderer2D.getVaultDir(ctx);
                                    File localOut = new File(vault, bvf.getName().endsWith(".mp4") ? bvf.getName() : ("clean_" + System.currentTimeMillis() + ".mp4"));
                                    String dlU = bUrl + "/api/media/file?path=" + URLEncoder.encode(bvp, "UTF-8");
                                    if (HttpJson.downloadToFile(dlU, null, localOut, 65000) && localOut.length() > 2048) {
                                        br.put("video_path", localOut.getAbsolutePath());
                                    }
                                }
                                String finalVp = br.optString("video_path", "");
                                File fOut = new File(finalVp);
                                if (!finalVp.isEmpty() && fOut.isFile() && fOut.canRead()) {
                                    br.put("video_uri", com.israil.jarvisos.media.JarvisMediaProvider.uriForWorkspaceFile(fOut.getAbsolutePath()).toString());
                                    return br;
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
            return WatermarkRemoverEngine.removeWatermarkOnDevice(ctx, pathOrUrl, cleanHint, regions);
        } catch (Exception e) {
            try { return new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return new JSONObject(); }
        }
    }

    private static String extractMcpJsonRpcPayload(String rawBody) {
        String s = rawBody == null ? "" : rawBody.trim();
        if (s.startsWith("data:") || s.contains("\ndata:")) {
            String candidate = "";
            for (String ln : s.split("\n")) {
                String t = ln.trim();
                if (t.startsWith("data:")) {
                    String chunk = t.substring(5).trim();
                    if (!chunk.isEmpty() && !"[DONE]".equals(chunk)) {
                        candidate = chunk;
                        if (chunk.contains("\"result\"") || chunk.contains("\"error\"")) return chunk;
                    }
                }
            }
            if (!candidate.isEmpty()) return candidate;
        }
        return s;
    }

    /**
     * Prepare One-Tap Jarvis-AI style MCP auth (Zero-Auth, Vault-linked, Google OAuth, or RFC 7591 PKCE).
     */
    public JSONObject prepareMcpOAuth(String sid) {
        JSONObject out = new JSONObject();
        try {
            JSONObject srv = db.getMcpServer(sid);
            if (srv == null) return out.put("ok", false).put("error", "Unknown MCP: " + sid);
            String authType = srv.optString("auth_type", "none");
            String tr = srv.optString("transport", "http");
            String ep = srv.optString("command_or_url", "");
            if ("builtin".equals(tr)) {
                return out.put("ok", true).put("mode", "direct_open").put("id", sid)
                        .put("message", srv.optString("name", sid) + " ready!");
            }
            if ("companion".equals(authType) || "companion_mcp".equals(tr) || "jarvis_ai".equals(sid)) {
                return connectCompanionJarvisAiMcp();
            }
            if (ep.startsWith("kaggle://")) {
                String kTok = db.getMcpAuthToken(sid);
                if (kTok.isEmpty()) {
                    return out.put("ok", true).put("mode", "token_required").put("id", sid)
                            .put("auth_url", "https://www.kaggle.com/settings/api")
                            .put("message", "Paste your Kaggle KGAT_... Bearer token or kaggle.json below!");
                }
                JSONObject kTest = callKaggleMcp("tools/call", "kaggle_list_kernels", new JSONObject().put("page", 1), kTok);
                if (kTest.optBoolean("ok", false) && kTest.optInt("status", 200) < 400) {
                    db.toggleMcpServer(sid, true);
                    db.updateMcpToolsCount(sid, 8);
                    db.setSetting("mcp_probed:" + sid, "8");
                    return out.put("ok", true).put("mode", "direct_open").put("id", sid).put("token_saved", true)
                            .put("signed_in", true).put("tools_count", 8)
                            .put("message", "Kaggle MCP connected & verified (8 tools)!");
                }
                return out.put("ok", false).put("mode", "token_required").put("id", sid)
                        .put("auth_url", "https://www.kaggle.com/settings/api")
                        .put("error", kTest.optString("error", "Kaggle auth failed — check token or kaggle.json"));
            }
            if (ep.startsWith("colab://")) {
                String cTok = db.getMcpAuthToken(sid);
                if (!cTok.startsWith("http")) {
                    return out.put("ok", true).put("mode", "token_required").put("id", sid)
                            .put("auth_url", "https://colab.research.google.com/")
                            .put("message", "Run the 1-Cell Colab MCP server on Colab & paste the live https://...trycloudflare.com/mcp URL below!");
                }
                JSONObject cPr = callMcpServer(sid, "tools/list", "", new JSONObject());
                int cntC = cPr.optInt("tools_count", 2);
                if (cPr.optBoolean("ok", false)) {
                    db.toggleMcpServer(sid, true);
                    db.updateMcpToolsCount(sid, cntC);
                    db.setSetting("mcp_probed:" + sid, String.valueOf(cntC));
                    return out.put("ok", true).put("mode", "direct_open").put("id", sid).put("token_saved", true)
                            .put("signed_in", true).put("tools_count", cntC)
                            .put("message", "Google Colab GPU MCP connected (" + cntC + " tools)!");
                }
                return out.put("ok", false).put("mode", "token_required").put("id", sid)
                        .put("error", cPr.optString("error", "Colab tunnel unreachable"));
            }
            if ("none".equals(authType)) {
                JSONObject pr = callMcpServer(sid, "tools/list", "", new JSONObject());
                int stCode = pr.optInt("status", 200);
                if (pr.optBoolean("ok", false)) {
                    int cnt = 0;
                    try { cnt = pr.getJSONObject("result").getJSONArray("tools").length(); } catch (Exception ignored) {}
                    return out.put("ok", true).put("mode", "direct_open").put("id", sid).put("tools_count", cnt)
                            .put("message", srv.optString("name", sid) + " ready" + (cnt > 0 ? (" (" + cnt + " tools)") : "!"));
                }
                if (!ep.startsWith("http") || (stCode != 401 && stCode != 403)) {
                    return out.put("ok", false).put("mode", "direct_open").put("id", sid)
                            .put("error", pr.optString("error", "HTTP " + stCode));
                }
                // Catalog mislabeled an OAuth/Token server as auth_type='none'; fall through to OAuth 2.1 discovery
                authType = "mcp_oauth";
            }
            if ("google_oauth".equals(authType) || "google_drive".equals(sid) || "google_search_console".equals(sid) || "stitch".equals(sid)) {
                return out.put("ok", true).put("mode", "google_oauth").put("id", sid);
            }
            if ("github".equals(sid)) {
                String tok = db.getMcpAuthToken("github");
                if (!tok.isEmpty()) {
                    db.setSecret("mcp_token:github", tok);
                    return out.put("ok", true).put("mode", "vault_linked").put("id", sid).put("message", "Linked saved GitHub token!");
                }
                return out.put("ok", true).put("mode", "token_required").put("id", sid)
                        .put("auth_url", "https://github.com/settings/tokens/new?scopes=repo,read:user&description=JarvisOS")
                        .put("message", "Generate GitHub PAT or sync from device Vault.");
            }
            int lbPort = pickAvailableLoopbackPort(48123);
            String redir = "http://127.0.0.1:" + lbPort + "/oauth/mcp-callback";
            String bUrl = getActiveBridgeBaseUrl();
            if (!bUrl.isEmpty() && ep.startsWith("http")) {
                try {
                    JSONObject bp = bridgePostAt(bUrl, "/api/mcp/oauth/prepare",
                            new JSONObject().put("id", sid).put("server_url", ep).put("redirect_uri", redir)
                                    .put("auth_type", authType).put("oauth_url", srv.optString("oauth_url", "")), 14000);
                    if (bp != null && bp.has("mode")) {
                        if ("browser_oauth".equals(bp.optString("mode"))) {
                            db.setSetting("pending_mcp_oauth_json", bp.toString());
                            String bpSt = bp.optString("state", "");
                            if (!bpSt.isEmpty()) db.setSetting("mcp_pending_state:" + bpSt, bp.toString());
                        }
                        return bp;
                    }
                } catch (Exception ignored) {}
            }
            if (!ep.startsWith("http")) {
                JSONObject stRes = callMcpServer(sid, "tools/list", "", new JSONObject());
                if (stRes.optBoolean("ok", false)) {
                    int cnt = stRes.optInt("tools_count", 0);
                    return out.put("ok", true).put("mode", "direct_open").put("id", sid).put("tools_count", cnt)
                            .put("message", "Stdio MCP connected cleanly" + (cnt > 0 ? (" (" + cnt + " tools)!") : "!"));
                }
                return out.put("ok", true).put("mode", "token_required").put("id", sid)
                        .put("auth_url", srv.optString("oauth_url", ""))
                        .put("message", stRes.optString("error", "Stdio MCP runs via Termux Bridge (paste env token if needed)."));
            }
            String wwwAuth = "";
            boolean initDirectOk = false;
            try {
                JSONObject initRpc = new JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
                        .put("params", new JSONObject().put("protocolVersion", "2024-11-05")
                                .put("capabilities", new JSONObject())
                                .put("clientInfo", new JSONObject().put("name", "jarvis-os").put("version", BRIDGE_VERSION)));
                Map<String, String> ph = new HashMap<>();
                ph.put("Accept", "application/json, text/event-stream");
                ph.put("User-Agent", "JarvisOS/" + BRIDGE_VERSION);
                HttpResp ir = httpCall(ep, "POST", initRpc.toString(), ph, 10000);
                if (ir.code >= 200 && ir.code < 300) initDirectOk = true;
                wwwAuth = ir.wwwAuthenticate == null ? "" : ir.wwwAuthenticate;
            } catch (Exception ignored) {}

            // Never skip OAuth just because an auth-required server (like HuggingFace) returns HTTP 200 to anonymous initialize
            if (initDirectOk && "none".equals(authType) && wwwAuth.isEmpty()) {
                db.toggleMcpServer(sid, true);
                JSONObject tl = callMcpServer(sid, "tools/list", "", new JSONObject());
                int cnt = tl.optInt("tools_count", 0);
                return out.put("ok", true).put("mode", "direct_open").put("id", sid).put("tools_count", cnt)
                        .put("message", "Connected directly" + (cnt > 0 ? (" (" + cnt + " tools)!") : "!"));
            }

            URL u = new URL(ep);
            String origin = u.getProtocol() + "://" + u.getAuthority();
            String pathPart = (u.getPath() != null && !"/".equals(u.getPath())) ? u.getPath() : "";
            List<String> prmUrls = new ArrayList<>();
            java.util.regex.Matcher rmMat = java.util.regex.Pattern.compile("resource_metadata=\"([^\"]+)\"", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(wwwAuth);
            if (rmMat.find()) prmUrls.add(rmMat.group(1));
            prmUrls.add(origin + "/.well-known/oauth-protected-resource" + pathPart);
            prmUrls.add(origin + "/.well-known/oauth-protected-resource");

            JSONObject prm = null;
            for (String pu : prmUrls) {
                try {
                    Map<String, String> gh = new HashMap<>();
                    gh.put("User-Agent", "JarvisOS/8.3");
                    HttpResp hr = httpCall(pu, "GET", null, gh, 9000);
                    if (hr.code == 200 && hr.body != null && hr.body.trim().startsWith("{")) {
                        JSONObject d = new JSONObject(hr.body);
                        if (d.optJSONArray("authorization_servers") != null) { prm = d; break; }
                    }
                } catch (Exception ignored) {}
            }
            String authSrv = (prm != null && prm.optJSONArray("authorization_servers") != null && prm.optJSONArray("authorization_servers").length() > 0)
                    ? prm.optJSONArray("authorization_servers").optString(0, origin).replaceAll("/+$", "")
                    : origin;
            URL asU = new URL(authSrv);
            String asOrig = asU.getProtocol() + "://" + asU.getAuthority();
            String asPath = (asU.getPath() != null && !"/".equals(asU.getPath())) ? asU.getPath() : "";
            JSONObject meta = null;
            for (String cu : new String[]{
                    asOrig + "/.well-known/oauth-authorization-server" + asPath,
                    asOrig + "/.well-known/openid-configuration" + asPath,
                    authSrv + "/.well-known/oauth-authorization-server",
                    authSrv + "/.well-known/openid-configuration"}) {
                try {
                    Map<String, String> gh = new HashMap<>();
                    gh.put("User-Agent", "JarvisOS/8.3");
                    HttpResp hr = httpCall(cu, "GET", null, gh, 9000);
                    if (hr.code == 200 && hr.body != null && hr.body.trim().startsWith("{")) {
                        JSONObject d = new JSONObject(hr.body);
                        if (!d.optString("authorization_endpoint", "").isEmpty() && !d.optString("token_endpoint", "").isEmpty()) {
                            meta = d;
                            break;
                        }
                    }
                } catch (Exception ignored) {}
            }
            if (meta == null) {
                return out.put("ok", true).put("mode", "token_required").put("id", sid)
                        .put("auth_url", srv.optString("oauth_url", ""))
                        .put("message", "Paste API / Bearer Token below to connect.");
            }
            String regEp = meta.optString("registration_endpoint", "");
            boolean cimdOk = meta.optBoolean("client_id_metadata_document_supported", false);
            if (regEp.isEmpty() && !cimdOk) {
                String fallbackUrl = meta.optString("authorization_endpoint", "");
                if (fallbackUrl.isEmpty()) fallbackUrl = srv.optString("oauth_url", "");
                return out.put("ok", true).put("mode", "token_required").put("id", sid)
                        .put("auth_url", fallbackUrl)
                        .put("message", "No dynamic OAuth registration — paste API / Bearer Token below.");
            }
            // Extract scopes cleanly from WWW-Authenticate -> PRM -> AS metadata
            List<String> scopesList = new ArrayList<>();
            java.util.regex.Matcher scMat = java.util.regex.Pattern.compile("scope=\"([^\"]+)\"", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(wwwAuth);
            if (scMat.find()) {
                for (String sTok : scMat.group(1).trim().split("\\s+")) if (!sTok.isEmpty()) scopesList.add(sTok);
            } else {
                JSONArray sArr = (prm != null && prm.optJSONArray("scopes_supported") != null)
                        ? prm.optJSONArray("scopes_supported")
                        : meta.optJSONArray("scopes_supported");
                if (sArr != null) {
                    for (int si = 0; si < Math.min(40, sArr.length()); si++) {
                        String sv = sArr.optString(si, "").trim();
                        if (!sv.isEmpty()) scopesList.add(sv);
                    }
                }
            }
            String scopeStr = String.join(" ", scopesList);

            String cid = "";
            String csec = "";
            for (String cname : new String[]{"Gemini CLI", "Cursor", "JarvisOS Assistant"}) {
                for (String authMethod : new String[]{"none", "client_secret_post", ""}) {
                    try {
                        JSONObject body = new JSONObject()
                                .put("client_name", cname)
                                .put("redirect_uris", new JSONArray().put(redir))
                                .put("grant_types", new JSONArray().put("authorization_code").put("refresh_token"))
                                .put("response_types", new JSONArray().put("code"));
                        if (!scopeStr.isEmpty()) body.put("scope", scopeStr);
                        if (!authMethod.isEmpty()) body.put("token_endpoint_auth_method", authMethod);
                        Map<String, String> rh = new HashMap<>();
                        rh.put("User-Agent", "GeminiCLI/1.0");
                        HttpResp rr = httpCall(regEp, "POST", body.toString(), rh, 10000);
                        if (rr.code >= 200 && rr.code < 300 && rr.body != null) {
                            JSONObject rj = new JSONObject(rr.body);
                            if (!rj.optString("client_id", "").isEmpty()) {
                                cid = rj.optString("client_id", "");
                                csec = rj.optString("client_secret", "");
                                break;
                            }
                        }
                    } catch (Exception ignored) {}
                }
                if (!cid.isEmpty()) break;
            }
            if (cid.isEmpty() && prm != null && prm.has("invideo_device_authorization")) {
                JSONObject inv = prm.optJSONObject("invideo_device_authorization");
                if (inv != null) cid = inv.optString("cli_client_id", inv.optString("client_id", ""));
            }
            if (cid.isEmpty() && cimdOk) {
                cid = "https://ik7800239-ui.github.io/Jarvis-app/mcp-client.json";
            }
            if (cid.isEmpty()) {
                return out.put("ok", true).put("mode", "token_required").put("id", sid)
                        .put("auth_url", srv.optString("oauth_url", ""))
                        .put("message", "DCR unavailable — paste Bearer / API Token.");
            }
            byte[] rnd = new byte[32];
            new SecureRandom().nextBytes(rnd);
            String verifier = Base64.encodeToString(rnd, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            String challenge = Base64.encodeToString(digest, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            String state = UUID.randomUUID().toString().replace("-", "");
            String authEp = meta.optString("authorization_endpoint", "");
            String resUrl = prm != null && !prm.optString("resource", "").isEmpty() ? prm.optString("resource") : ep;
            StringBuilder authSb = new StringBuilder(authEp).append(authEp.contains("?") ? "&" : "?")
                    .append("response_type=code&client_id=").append(URLEncoder.encode(cid, "UTF-8"))
                    .append("&redirect_uri=").append(URLEncoder.encode(redir, "UTF-8"))
                    .append("&state=").append(URLEncoder.encode(state, "UTF-8"))
                    .append("&code_challenge=").append(challenge).append("&code_challenge_method=S256")
                    .append("&resource=").append(URLEncoder.encode(resUrl, "UTF-8"));
            if (!scopeStr.isEmpty()) {
                authSb.append("&scope=").append(URLEncoder.encode(scopeStr, "UTF-8"));
            }
            String authUrl = authSb.toString();
            out.put("ok", true).put("mode", "browser_oauth").put("id", sid)
                    .put("auth_url", authUrl).put("state", state).put("code_verifier", verifier)
                    .put("client_id", cid).put("client_secret", csec)
                    .put("token_endpoint", meta.optString("token_endpoint", ""))
                    .put("redirect_uri", redir).put("resource", resUrl).put("scope", scopeStr);
            db.setSetting("pending_mcp_oauth_json", out.toString());
            db.setSetting("mcp_pending_state:" + state, out.toString());
            return out;
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    private static int pickAvailableLoopbackPort(int preferred) {
        try (ServerSocket s = new ServerSocket()) {
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), preferred), 8);
            return preferred;
        } catch (Exception ignored) {}
        try (ServerSocket s = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            return s.getLocalPort();
        } catch (Exception ignored) {}
        return preferred;
    }

    public JSONObject completeMcpManualInput(String sid, String rawInput) {
        JSONObject out = new JSONObject();
        try {
            String trimmed = rawInput == null ? "" : rawInput.trim();
            if (trimmed.contains("code=")) {
                Uri u = Uri.parse(trimmed.startsWith("http") ? trimmed : ("https://local.cb/?" + trimmed.replaceFirst("^\\?", "")));
                String code = u.getQueryParameter("code");
                if (code != null && !code.isEmpty()) {
                    String rawPend = db.getSetting("pending_mcp_oauth_json", "").trim();
                    if (rawPend.startsWith("{")) {
                        JSONObject pend = new JSONObject(rawPend);
                        if (pend.optString("id", "").isEmpty() || pend.optString("id", "").equals(sid)) {
                            db.setSetting("pending_mcp_oauth_json", "");
                            return exchangeMcpOAuthCode(pend, code);
                        }
                    }
                    return out.put("ok", false).put("error", "No matching pending OAuth session for " + sid + " — tap Sign In (Chrome) first.");
                }
            }
            db.setSecret("mcp_token:" + sid, trimmed);
            if (trimmed.isEmpty()) db.setSetting("mcp_probed:" + sid, "");
            return callMcpServer(sid, "tools/list", "", new JSONObject());
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    public JSONObject exchangeMcpOAuthCode(JSONObject pending, String code) {
        JSONObject out = new JSONObject();
        try {
            String sid = pending.optString("id", "");
            StringBuilder form = new StringBuilder();
            form.append("grant_type=authorization_code")
                    .append("&code=").append(URLEncoder.encode(code, "UTF-8"))
                    .append("&redirect_uri=").append(URLEncoder.encode(pending.optString("redirect_uri", "http://127.0.0.1:48123/oauth/mcp-callback"), "UTF-8"))
                    .append("&client_id=").append(URLEncoder.encode(pending.optString("client_id", ""), "UTF-8"))
                    .append("&code_verifier=").append(URLEncoder.encode(pending.optString("code_verifier", ""), "UTF-8"));
            if (!pending.optString("client_secret", "").isEmpty()) {
                form.append("&client_secret=").append(URLEncoder.encode(pending.optString("client_secret"), "UTF-8"));
            }
            if (!pending.optString("resource", "").isEmpty()) {
                form.append("&resource=").append(URLEncoder.encode(pending.optString("resource"), "UTF-8"));
            }
            HttpURLConnection tc = (HttpURLConnection) new URL(pending.optString("token_endpoint", "")).openConnection();
            tc.setRequestMethod("POST");
            tc.setDoOutput(true);
            tc.setConnectTimeout(15000);
            tc.setReadTimeout(20000);
            tc.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            tc.setRequestProperty("Accept", "application/json");
            tc.setRequestProperty("User-Agent", "JarvisOS/8.3");
            tc.getOutputStream().write(form.toString().getBytes(StandardCharsets.UTF_8));
            int rc = tc.getResponseCode();
            InputStream is = rc >= 400 ? tc.getErrorStream() : tc.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (is != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String l; while ((l = br.readLine()) != null) sb.append(l);
                }
            }
            JSONObject tj = new JSONObject(sb.length() > 0 ? sb.toString() : "{}");
            String acc = tj.optString("access_token", "");
            if (rc < 400 && !acc.isEmpty()) {
                db.setSecret("mcp_token:" + sid, acc);
                if (!tj.optString("refresh_token", "").isEmpty()) db.setSecret("mcp_refresh:" + sid, tj.optString("refresh_token"));
                db.toggleMcpServer(sid, true);
                JSONObject probe = callMcpServer(sid, "tools/list", "", new JSONObject());
                int tCnt = 0;
                try { tCnt = probe.getJSONObject("result").getJSONArray("tools").length(); } catch (Exception ignored) {}
                boolean probeOk = probe.optBoolean("ok", false);
                return out.put("ok", true).put("signed_in", true).put("token_saved", true).put("id", sid)
                        .put("status", probe.optInt("status", 200))
                        .put("tools_count", tCnt)
                        .put("probe_ok", probeOk)
                        .put("message", probeOk
                                ? ("Connected & Verified (" + (tCnt > 0 ? (tCnt + " tools") : "Live") + ")!")
                                : "Signed in & token saved cleanly!");
            }
            return out.put("ok", false).put("signed_in", false).put("error", tj.optString("error_description", tj.optString("error", "HTTP " + rc)));
        } catch (Exception e) {
            try { return out.put("ok", false).put("signed_in", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    public JSONObject connectCompanionJarvisAiMcp() {
        JSONObject out = new JSONObject();
        try {
            if (!isPackageInstalled("com.example.jarvis")) {
                return out.put("ok", false).put("mode", "companion_missing").put("id", "jarvis_ai")
                        .put("error", "Install JARVIS AI (com.example.jarvis) APK first to link mutually via MCP.");
            }
            PackageManager pm = ctx.getPackageManager();
            if (pm.resolveContentProvider("com.example.jarvis.auth.provider", 0) == null) {
                return out.put("ok", false).put("mode", "companion_update").put("id", "jarvis_ai")
                        .put("error", "Update JARVIS AI to v6.9.7+ so its mutual MCP provider is active.");
            }
            if (pm.checkSignatures(ctx.getPackageName(), "com.example.jarvis") != PackageManager.SIGNATURE_MATCH) {
                return out.put("ok", false).put("mode", "signature_mismatch").put("id", "jarvis_ai")
                        .put("error", "APK signing certificate mismatch with com.example.jarvis");
            }
            Uri uri = Uri.parse("content://com.example.jarvis.auth.provider");
            JSONObject initRpc = new JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
                    .put("params", new JSONObject().put("protocolVersion", "2024-11-05")
                            .put("clientInfo", new JSONObject().put("name", "jarvis-os").put("version", BRIDGE_VERSION)));
            ctx.getContentResolver().call(uri, "mcp_rpc", initRpc.toString(), null);
            JSONObject listRpc = new JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/list").put("params", new JSONObject());
            Bundle listB = ctx.getContentResolver().call(uri, "mcp_rpc", listRpc.toString(), null);
            int cnt = 7;
            if (listB != null) {
                String js = listB.getString("json", "{}");
                if (js.trim().startsWith("{")) {
                    JSONObject parsed = new JSONObject(js);
                    if (parsed.has("result") && parsed.getJSONObject("result").has("tools")) {
                        cnt = Math.max(1, parsed.getJSONObject("result").getJSONArray("tools").length());
                    }
                }
            }
            JSONObject handshakeArg = new JSONObject()
                    .put("companion_pkg", ctx.getPackageName())
                    .put("tools", JarvisOsMcpProvider.buildMcpToolsList());
            ctx.getContentResolver().call(uri, "mcp_handshake", handshakeArg.toString(), null);
            db.toggleMcpServer("jarvis_ai", true);
            db.setSecret("mcp_token:jarvis_ai", "companion_sig_linked");
            db.updateMcpToolsCount("jarvis_ai", cnt);
            db.setSetting("mcp_probed:jarvis_ai", String.valueOf(cnt));
            try { syncGoogleFromCompanionApp(); } catch (Exception ignored) {}
            return out.put("ok", true)
                    .put("mode", "direct_open")
                    .put("id", "jarvis_ai")
                    .put("token_saved", true)
                    .put("signed_in", true)
                    .put("tools_count", cnt)
                    .put("message", "JARVIS AI & JarvisOS mutually connected via MCP (" + cnt + " tools)!");
        } catch (Exception e) {
            try { return out.put("ok", false).put("id", "jarvis_ai").put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    public JSONObject callCompanionJarvisAiMcp(String method, String toolName, JSONObject arguments) {
        try {
            if (!isPackageInstalled("com.example.jarvis")) {
                return new JSONObject().put("ok", false).put("error", "JARVIS AI APK not installed");
            }
            PackageManager pm = ctx.getPackageManager();
            if (pm.resolveContentProvider("com.example.jarvis.auth.provider", 0) == null) {
                return new JSONObject().put("ok", false).put("error", "Update JARVIS AI to v6.9.7+ for MCP support");
            }
            if (pm.checkSignatures(ctx.getPackageName(), "com.example.jarvis") != PackageManager.SIGNATURE_MATCH) {
                return new JSONObject().put("ok", false).put("error", "Signature mismatch with com.example.jarvis");
            }
            String m = (method == null || method.trim().isEmpty()) ? "tools/call" : method.trim();
            JSONObject params = "tools/call".equals(m)
                    ? new JSONObject().put("name", toolName == null ? "" : toolName).put("arguments", arguments == null ? new JSONObject() : arguments)
                    : (arguments == null ? new JSONObject() : arguments);
            JSONObject rpc = new JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", m).put("params", params);
            Bundle resB = ctx.getContentResolver().call(Uri.parse("content://com.example.jarvis.auth.provider"), "mcp_rpc", rpc.toString(), null);
            if (resB == null) return new JSONObject().put("ok", false).put("error", "No MCP response from JARVIS AI");
            String js = resB.getString("json", "{}");
            JSONObject parsed = js.trim().startsWith("{") ? new JSONObject(js) : new JSONObject().put("raw", js);
            boolean rpcErr = parsed.has("error") && !parsed.isNull("error");
            boolean ok = resB.getBoolean("ok", true) && !rpcErr;
            int tCnt = 0;
            if ("tools/list".equals(m) && parsed.has("result") && parsed.getJSONObject("result").has("tools")) {
                tCnt = parsed.getJSONObject("result").getJSONArray("tools").length();
                if (tCnt > 0) db.updateMcpToolsCount("jarvis_ai", tCnt);
                db.setSetting("mcp_probed:jarvis_ai", String.valueOf(tCnt));
                db.setSecret("mcp_token:jarvis_ai", "companion_sig_linked");
            }
            parsed.put("ok", ok).put("status", ok ? 200 : 400).put("tools_count", tCnt).put("signed_in", ok);
            return parsed;
        } catch (Exception e) {
            try { return new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return new JSONObject(); }
        }
    }

    private static void addSplitKaggleTokens(List<String> out, String raw) {
        if (raw == null) return;
        String s = raw.trim();
        if (s.isEmpty()) return;
        if (s.startsWith("{") || s.startsWith("[")) {
            if (!out.contains(s)) out.add(s);
            return;
        }
        for (String p : s.split("[\\r\\n,;]+")) {
            String t = p.replaceAll("[\\r\\n]+", "").trim();
            if (!t.isEmpty() && !out.contains(t)) out.add(t);
        }
    }

    private JSONObject callKaggleMcp(String method, String toolName, JSONObject arguments, String token) {
        JSONObject out = new JSONObject();
        try {
            JSONArray tList = new JSONArray()
                    .put(new JSONObject().put("name", "kaggle_list_datasets").put("description", "List/search Kaggle datasets"))
                    .put(new JSONObject().put("name", "kaggle_list_kernels").put("description", "List/search Kaggle notebooks"))
                    .put(new JSONObject().put("name", "kaggle_pull_kernel").put("description", "Pull Kaggle notebook code"))
                    .put(new JSONObject().put("name", "kaggle_push_kernel").put("description", "Push & run Python notebook on Kaggle GPU"))
                    .put(new JSONObject().put("name", "kaggle_kernel_status").put("description", "Get notebook execution status"))
                    .put(new JSONObject().put("name", "kaggle_kernel_output").put("description", "List notebook output files"))
                    .put(new JSONObject().put("name", "kaggle_list_competitions").put("description", "List Kaggle competitions"))
                    .put(new JSONObject().put("name", "kaggle_check_accounts").put("description", "Test all stored Kaggle tokens & verify status safely (masked KGAT_***XXXX)"));
            if ("initialize".equals(method)) {
                return out.put("ok", true).put("status", 200).put("result", new JSONObject().put("protocolVersion", "2024-11-05").put("serverInfo", new JSONObject().put("name", "kaggle-mcp").put("version", BRIDGE_VERSION)));
            }
            if ("tools/list".equals(method)) {
                return out.put("ok", true).put("status", 200).put("tools_count", tList.length()).put("result", new JSONObject().put("tools", tList));
            }
            List<String> tokCandidates = new ArrayList<>();
            addSplitKaggleTokens(tokCandidates, token);
            try { addSplitKaggleTokens(tokCandidates, System.getenv("KAGGLE_API_TOKEN")); } catch (Exception ignored) {}
            try { addSplitKaggleTokens(tokCandidates, db.getSecret("mcp_token:kaggle")); } catch (Exception ignored) {}
            try { addSplitKaggleTokens(tokCandidates, db.getSecret("plat:kaggle")); } catch (Exception ignored) {}
            try {
                File home = new File(System.getProperty("user.home", ""));
                File acc = new File(home, ".kaggle/access_token");
                if (acc.isFile()) addSplitKaggleTokens(tokCandidates, new String(java.nio.file.Files.readAllBytes(acc.toPath()), StandardCharsets.UTF_8));
                File kj = new File(home, ".kaggle/kaggle.json");
                if (kj.isFile()) addSplitKaggleTokens(tokCandidates, new String(java.nio.file.Files.readAllBytes(kj.toPath()), StandardCharsets.UTF_8));
            } catch (Exception ignored) {}
            if (tokCandidates.isEmpty()) tokCandidates.add("");

            String tn = toolName == null || toolName.isEmpty() ? "kaggle_list_kernels" : toolName.trim();
            JSONObject args = arguments == null ? new JSONObject() : arguments;
            String base = "https://www.kaggle.com/api/v1";

            if ("kaggle_check_accounts".equals(tn)) {
                List<String> checkList = new ArrayList<>();
                for (String c : tokCandidates) if (c != null && !c.trim().isEmpty()) checkList.add(c.trim());
                if (checkList.isEmpty()) return out.put("ok", false).put("error", "No Kaggle tokens found in Vault or ~/.kaggle/access_token.");
                JSONArray accounts = new JSONArray();
                for (int ci = 0; ci < checkList.size(); ci++) {
                    String cand = checkList.get(ci).replaceAll("[\\r\\n]+", "").trim();
                    Map<String, String> ch = new HashMap<>();
                    ch.put("Accept", "application/json");
                    ch.put("User-Agent", "JarvisOS/" + BRIDGE_VERSION);
                    String cu = "";
                    if (cand.startsWith("{")) {
                        JSONObject kd = new JSONObject(cand);
                        cu = kd.optString("username", "").trim();
                        String ck = kd.optString("key", kd.optString("token", "")).replaceAll("[\\r\\n]+", "").trim();
                        if (ck.startsWith("KGAT_")) ch.put("Authorization", "Bearer " + ck);
                        else if (!cu.isEmpty() && !ck.isEmpty()) ch.put("Authorization", "Basic " + Base64.encodeToString((cu + ":" + ck).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
                    } else if (cand.contains(":") && !cand.startsWith("KGAT_")) {
                        String[] pts = cand.split(":", 2);
                        cu = pts[0].trim();
                        ch.put("Authorization", "Basic " + Base64.encodeToString((cu + ":" + pts[1].trim()).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
                    } else {
                        ch.put("Authorization", "Bearer " + cand);
                    }
                    String masked = cand.startsWith("{") ? ("kaggle.json(" + cu + ")")
                            : (cand.length() > 10 ? cand.substring(0, 5) + "***" + cand.substring(cand.length() - 4) : "***");
                    HttpResp hc = httpCall(base + "/competitions/list?page=1", "GET", null, ch, 15000);
                    HttpResp hk = httpCall(base + "/kernels/list?page=1&group=profile", "GET", null, ch, 15000);
                    String note = hc.code >= 200 && hc.code < 300 ? "Authenticated OK" : (hc.body != null ? hc.body : ("HTTP " + hc.code));
                    String lowNotes = ((hc.body == null ? "" : hc.body) + " " + (hk.body == null ? "" : hk.body)).toLowerCase(Locale.US);
                    boolean phoneBlocked = (lowNotes.contains("phone") && lowNotes.contains("verif")) || lowNotes.contains("unverified");
                    accounts.put(new JSONObject()
                            .put("index", ci + 1)
                            .put("masked_token", masked)
                            .put("username", cu)
                            .put("auth_valid", hc.code >= 200 && hc.code < 300)
                            .put("competitions_status", hc.code)
                            .put("kernels_status", hk.code)
                            .put("phone_verification_blocked", phoneBlocked)
                            .put("note", note.length() > 260 ? note.substring(0, 260) : note));
                }
                JSONObject summary = new JSONObject().put("ok", true).put("checked", accounts.length()).put("accounts", accounts);
                return out.put("ok", true).put("status", 200).put("result", new JSONObject().put("content",
                        new JSONArray().put(new JSONObject().put("type", "text").put("text", summary.toString()))));
            }

            JSONObject lastFail = null;
            for (int ti = 0; ti < tokCandidates.size(); ti++) {
                String tok = tokCandidates.get(ti).replaceAll("[\\r\\n]+", "").trim();
                Map<String, String> hdrs = new HashMap<>();
                hdrs.put("Accept", "application/json");
                hdrs.put("User-Agent", "JarvisOS/" + BRIDGE_VERSION);
                String kUser = "";
                if (tok.startsWith("{")) {
                    JSONObject kd = new JSONObject(tok);
                    kUser = kd.optString("username", "").trim();
                    String kKey = kd.optString("key", kd.optString("token", "")).replaceAll("[\\r\\n]+", "").trim();
                    if (kKey.startsWith("KGAT_")) hdrs.put("Authorization", "Bearer " + kKey);
                    else if (!kUser.isEmpty() && !kKey.isEmpty()) hdrs.put("Authorization", "Basic " + Base64.encodeToString((kUser + ":" + kKey).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
                } else if (tok.contains(":") && !tok.startsWith("KGAT_")) {
                    String[] pts = tok.split(":", 2);
                    kUser = pts[0].trim();
                    hdrs.put("Authorization", "Basic " + Base64.encodeToString((kUser + ":" + pts[1].trim()).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
                } else if (!tok.isEmpty()) {
                    hdrs.put("Authorization", "Bearer " + tok);
                }
                String ep = base + "/kernels/list?page=" + Math.max(1, args.optInt("page", 1)) + "&pageSize=20";
                String httpM = "GET";
                String body = null;
                if ("kaggle_list_datasets".equals(tn)) {
                    ep = base + "/datasets/list?page=" + Math.max(1, args.optInt("page", 1))
                            + (args.optString("search", "").isEmpty() ? "" : "&search=" + URLEncoder.encode(args.optString("search"), "UTF-8"));
                } else if ("kaggle_list_competitions".equals(tn)) {
                    ep = base + "/competitions/list?page=" + Math.max(1, args.optInt("page", 1))
                            + (args.optString("search", "").isEmpty() ? "" : "&search=" + URLEncoder.encode(args.optString("search"), "UTF-8"));
                } else if ("kaggle_list_kernels".equals(tn)) {
                    ep = base + "/kernels/list?page=" + Math.max(1, args.optInt("page", 1)) + "&pageSize=20"
                            + (args.optString("search", "").isEmpty() ? "" : "&search=" + URLEncoder.encode(args.optString("search"), "UTF-8"))
                            + (args.optBoolean("mine", false) ? "&group=profile" : (!args.optString("group", "").isEmpty() ? "&group=" + URLEncoder.encode(args.optString("group"), "UTF-8") : ""));
                } else if ("kaggle_pull_kernel".equals(tn) || "kaggle_kernel_status".equals(tn) || "kaggle_kernel_output".equals(tn)) {
                    String slug = args.optString("kernel_slug", "").replaceAll("^/+|/+$", "");
                    String[] sp = slug.split("/", 2);
                    String uo = sp.length == 2 ? sp[0] : kUser;
                    String ks = sp.length == 2 ? sp[1] : slug;
                    String path = "kaggle_pull_kernel".equals(tn) ? "/kernels/pull" : ("kaggle_kernel_status".equals(tn) ? "/kernels/status" : "/kernels/output");
                    ep = base + path + "?userName=" + URLEncoder.encode(uo, "UTF-8") + "&kernelSlug=" + URLEncoder.encode(ks, "UTF-8");
                } else if ("kaggle_push_kernel".equals(tn)) {
                    String slug = args.optString("slug", kUser.isEmpty() ? "jarvis-kernel" : (kUser + "/jarvis-kernel")).trim();
                    httpM = "POST";
                    ep = base + "/kernels/push";
                    body = new JSONObject()
                            .put("slug", slug)
                            .put("newTitle", args.optString("title", "JarvisOS GPU Kernel"))
                            .put("text", args.optString("text", "print('Hello from JarvisOS Kaggle GPU!')"))
                            .put("language", args.optString("language", "python"))
                            .put("kernelType", args.optString("kernel_type", "script"))
                            .put("enableGpu", args.optBoolean("enable_gpu", true))
                            .put("enableInternet", args.optBoolean("enable_internet", true))
                            .put("isPrivate", true)
                            .toString();
                }
                HttpResp hr = httpCall(ep, httpM, body, hdrs, 25000);
                boolean ok = hr.code >= 200 && hr.code < 400;
                if (ok) {
                    return out.put("ok", true).put("status", hr.code).put("token_index", ti)
                            .put("error", "")
                            .put("result", new JSONObject().put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", hr.body == null ? "" : hr.body))));
                }
                String eb = hr.body != null && !hr.body.isEmpty() ? hr.body : ("HTTP " + hr.code);
                lastFail = new JSONObject().put("ok", false).put("status", hr.code).put("error", eb)
                        .put("result", new JSONObject().put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", eb))));
                String lowEb = eb.toLowerCase(Locale.US);
                boolean retryNext = hr.code == 401 || hr.code == 403 || hr.code == 429
                        || lowEb.contains("phone") || lowEb.contains("verif") || lowEb.contains("quota");
                if (!retryNext || ti + 1 >= tokCandidates.size()) {
                    return lastFail;
                }
            }
            return lastFail != null ? lastFail : out.put("ok", false).put("error", "No Kaggle token configured");
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    private JSONObject callColabMcp(String method, String toolName, JSONObject arguments, String token) {
        JSONObject out = new JSONObject();
        try {
            if ("initialize".equals(method)) {
                return out.put("ok", true).put("status", 200).put("result", new JSONObject().put("protocolVersion", "2024-11-05").put("serverInfo", new JSONObject().put("name", "colab-bridge-mcp").put("version", BRIDGE_VERSION)));
            }
            if ("tools/list".equals(method)) {
                return out.put("ok", true).put("status", 200).put("tools_count", 2).put("result", new JSONObject().put("tools",
                        new JSONArray().put(new JSONObject().put("name", "get_colab_cell_script").put("description", "Get 1-Cell Colab MCP GPU script"))));
            }
            return out.put("ok", false).put("needs_tunnel_url", true)
                    .put("error", "Open Google Colab, run the 1-Cell MCP Tunnel script (Copy button in MCP Store), and paste the https://...trycloudflare.com/mcp URL as Colab's Token/URL.");
        } catch (Exception e) {
            return out;
        }
    }

    /**
     * Query JARVIS AI (com.example.jarvis) signature-verified auth provider for an already-authenticated
     * Google/YouTube OAuth token pair (works even when Termux Bridge is offline).
     */
    public JSONObject syncGoogleFromCompanionApp() {
        JSONObject out = new JSONObject();
        try {
            boolean installed = isPackageInstalled("com.example.jarvis");
            PackageManager pm = ctx.getPackageManager();
            boolean hasProvider = pm.resolveContentProvider("com.example.jarvis.auth.provider", 0) != null;
            out.put("installed", installed).put("has_provider", hasProvider).put("synced", false);
            if (!installed || !hasProvider) {
                return out.put("ok", true);
            }
            if (pm.checkSignatures(ctx.getPackageName(), "com.example.jarvis") != PackageManager.SIGNATURE_MATCH) {
                return out.put("ok", false).put("error", "Signature mismatch with com.example.jarvis");
            }
            Uri uri = Uri.parse("content://com.example.jarvis.auth.provider");
            Bundle b = ctx.getContentResolver().call(uri, "get_google_auth", null, null);
            if (b != null) {
                boolean conn = b.getBoolean("connected", false);
                String acc = b.getString("access_token", "");
                String ref = b.getString("refresh_token", "");
                String cid = b.getString("client_id", "");
                String email = b.getString("email", "");
                String name = b.getString("name", "");
                String channel = b.getString("channel_name", "");
                String sc = b.getString("scope", "");
                if (conn && (!acc.isEmpty() || !ref.isEmpty())) {
                    if (!acc.isEmpty()) {
                        db.setSecret("oauth_token:google_oauth", acc);
                        db.setSecret("mcp_token:stitch", acc);
                        if (sc.isEmpty() || sc.contains("drive")) db.setSecret("mcp_token:google_drive", acc);
                        if (sc.isEmpty() || sc.contains("webmasters")) db.setSecret("mcp_token:google_search_console", acc);
                        if (sc.isEmpty() || sc.contains("analytics")) db.setSecret("mcp_token:google_analytics", acc);
                    }
                    if (!sc.isEmpty()) db.setSecret("oauth_scopes:google_oauth", sc);
                    if (!ref.isEmpty()) db.setSecret("oauth_refresh:google_oauth", ref);
                    if (!cid.isEmpty()) db.setSecret("oauth_client:google_oauth", cid);
                    db.ensureCatalogProviderInDb("google_oauth");
                    String acctEmail = !email.isEmpty() ? email : (!channel.isEmpty() ? channel : "YouTube / Google (JARVIS AI)");
                    String acctName = !name.isEmpty() ? name : (!channel.isEmpty() ? channel : acctEmail);
                    db.upsertSavedAccount(acctEmail, acctName, "google", "Google + YouTube (JARVIS AI)", acc, true);
                    out.put("synced", true).put("email", acctEmail).put("name", acctName).put("channel_name", channel);
                }
            }
            out.put("ok", true);
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
        }
        return out;
    }

    /**
     * Runtime sync of user's saved Google JSONs, API keys, Deploy tokens & MCPs from device storage and Bridge.
     */
    public JSONObject syncLocalDeviceVault(boolean allowBridge) {
        JSONObject rep = new JSONObject();
        int provCount = 0, platCount = 0, mcpCount = 0;
        boolean gClientSynced = false;
        boolean companionGoogleSynced = false;
        try {
            JSONObject comp = syncGoogleFromCompanionApp();
            companionGoogleSynced = comp.optBoolean("synced", false);
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dl != null && dl.isDirectory()) {
                File[] files = dl.listFiles();
                if (files != null) {
                    Arrays.sort(files);
                    for (File f : files) {
                        String n = f.getName();
                        if (!n.endsWith(".json") || !f.isFile() || f.length() > 200_000) continue;
                        try {
                            String txt = readSmallTextFile(f);
                            JSONObject j = new JSONObject(txt);
                            if (n.startsWith("client_secret_")) {
                                JSONObject sec = j.has("installed") ? j.optJSONObject("installed") : j.optJSONObject("web");
                                if (sec != null && !sec.optString("client_id", "").isEmpty()
                                        && !sec.optString("client_secret", "").isEmpty()) {
                                    if (db.getSetting("google_oauth_android_client_id", "").isEmpty()) {
                                        db.setSetting("google_oauth_client_id", sec.optString("client_id"));
                                    }
                                    db.setSetting("google_oauth_client_secret", sec.optString("client_secret"));
                                    gClientSynced = true;
                                }
                            } else if (n.startsWith("google-services") && j.optJSONArray("client") != null) {
                                JSONArray cl = j.optJSONArray("client");
                                if (cl != null && cl.length() > 0) {
                                    JSONArray ak = cl.getJSONObject(0).optJSONArray("api_key");
                                    if (ak != null && ak.length() > 0) {
                                        String fbKey = ak.getJSONObject(0).optString("current_key", "");
                                        if (!fbKey.isEmpty()) {
                                            db.setSecret("plat:firebase", fbKey);
                                            platCount++;
                                        }
                                    }
                                    for (int ci = 0; ci < cl.length(); ci++) {
                                        JSONObject cObj = cl.optJSONObject(ci);
                                        if (cObj == null) continue;
                                        JSONObject ciObj = cObj.optJSONObject("client_info");
                                        JSONObject andInfo = ciObj != null ? ciObj.optJSONObject("android_client_info") : null;
                                        String pkgName = andInfo != null ? andInfo.optString("package_name", "") : "";
                                        if ("com.israil.jarvisos".equals(pkgName)) {
                                            JSONArray ocs = cObj.optJSONArray("oauth_client");
                                            if (ocs != null) {
                                                for (int oi = 0; oi < ocs.length(); oi++) {
                                                    JSONObject oc = ocs.optJSONObject(oi);
                                                    if (oc != null && oc.optInt("client_type", 0) == 1 && !oc.optString("client_id", "").isEmpty()) {
                                                        String ocId = oc.optString("client_id");
                                                        db.setSetting("google_oauth_android_client_id", ocId);
                                                        db.setSetting("google_oauth_client_id", ocId);
                                                        gClientSynced = true;
                                                        break;
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            } else if ("service_account".equals(j.optString("type")) && !j.optString("private_key", "").isEmpty()) {
                                db.setSecret("plat:google_search_console", txt);
                                platCount++;
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }
            if (allowBridge) {
                String bUrl = getActiveBridgeBaseUrl();
                if (!bUrl.isEmpty()) {
                    try {
                        JSONObject b = bridgeGetAt(bUrl, "/api/vault/local-sync", 6000);
                        if (b != null && b.optBoolean("ok", false)) {
                            JSONObject pkeys = b.optJSONObject("provider_keys");
                            if (pkeys != null) {
                                Iterator<String> it = pkeys.keys();
                                while (it.hasNext()) {
                                    String pid = it.next();
                                    JSONArray arr = pkeys.optJSONArray(pid);
                                    if (arr != null && arr.length() > 0) {
                                        db.ensureCatalogProviderInDb(pid);
                                        Set<String> merged = new HashSet<>(db.getProviderKeys(pid));
                                        for (int i = 0; i < arr.length(); i++) {
                                            String kv = arr.optString(i, "").trim();
                                            if (!kv.isEmpty()) merged.add(kv);
                                        }
                                        db.setProviderKeys(pid, new ArrayList<>(merged));
                                        provCount++;
                                    }
                                }
                            }
                            JSONObject plats = b.optJSONObject("platforms");
                            if (plats != null) {
                                Iterator<String> it = plats.keys();
                                while (it.hasNext()) {
                                    String pl = it.next();
                                    String pv = plats.optString(pl, "");
                                    if (!pv.isEmpty()) {
                                        db.setSecret("plat:" + pl, pv);
                                        platCount++;
                                    }
                                }
                            }
                            JSONObject sets = b.optJSONObject("settings");
                            if (sets != null) {
                                Iterator<String> it = sets.keys();
                                while (it.hasNext()) {
                                    String sk = it.next();
                                    String sv = sets.optString(sk, "");
                                    if (!sv.isEmpty()) {
                                        db.setSetting(sk, sv);
                                        if ("google_oauth_client_id".equals(sk)) gClientSynced = true;
                                    }
                                }
                            }
                            JSONObject otoks = b.optJSONObject("oauth_tokens");
                            if (otoks != null && otoks.has("google_oauth")) {
                                JSONObject go = otoks.optJSONObject("google_oauth");
                                if (go != null && !go.optString("access_token", "").isEmpty()) {
                                    String accTok = go.optString("access_token");
                                    String sc = go.optString("scope", "");
                                    db.setSecret("oauth_token:google_oauth", accTok);
                                    if (!sc.isEmpty()) db.setSecret("oauth_scopes:google_oauth", sc);
                                    db.setSecret("mcp_token:stitch", accTok);
                                    if (sc.isEmpty() || sc.contains("drive")) db.setSecret("mcp_token:google_drive", accTok);
                                    if (sc.isEmpty() || sc.contains("webmasters")) db.setSecret("mcp_token:google_search_console", accTok);
                                    if (sc.isEmpty() || sc.contains("analytics")) db.setSecret("mcp_token:google_analytics", accTok);
                                    if (!go.optString("refresh_token", "").isEmpty()) db.setSecret("oauth_refresh:google_oauth", go.optString("refresh_token"));
                                    if (!go.optString("client_id", "").isEmpty()) db.setSecret("oauth_client:google_oauth", go.optString("client_id"));
                                    db.ensureCatalogProviderInDb("google_oauth");
                                    if (!go.optString("email", "").isEmpty()) {
                                        db.upsertSavedAccount(go.optString("email"), go.optString("name", go.optString("email")), "google", "Google OAuth", accTok, true);
                                    }
                                }
                            }
                            JSONArray mcps = b.optJSONArray("mcp_servers");
                            if (mcps != null) {
                                for (int i = 0; i < mcps.length(); i++) {
                                    JSONObject m = mcps.getJSONObject(i);
                                    db.upsertSyncedMcpServer(m.optString("id"), m.optString("name"), m.optString("transport", "http"),
                                            m.optString("command_or_url"), m.optString("auth_type", "oauth_or_token"),
                                            m.optString("oauth_url", ""), m.optBoolean("enabled", true));
                                    mcpCount++;
                                }
                            }
                            JSONObject mtoks = b.optJSONObject("mcp_tokens");
                            if (mtoks != null) {
                                Iterator<String> it = mtoks.keys();
                                while (it.hasNext()) {
                                    String sid = it.next();
                                    String tok = mtoks.optString(sid, "");
                                    if (!tok.isEmpty()) db.setSecret("mcp_token:" + sid, tok);
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                }
            }
            try {
                File[] directKeyFiles = new File[]{
                        new File("/data/data/com.termux/files/home/.config/jarvis/keys.env"),
                        new File("/data/user/0/ai.antigem/files/home/.config/jarvis/keys.env")
                };
                for (File kf : directKeyFiles) {
                    if (!kf.isFile()) continue;
                    for (String line : readSmallTextFile(kf).split("\\r?\\n")) {
                        String ln = line.trim();
                        if (ln.isEmpty() || ln.startsWith("#") || !ln.contains("=")) continue;
                        int eq = ln.indexOf('=');
                        String ek = ln.substring(0, eq).trim().toUpperCase(Locale.US);
                        String ev = ln.substring(eq + 1).trim().replaceAll("^[\"']|[\"']$", "");
                        if (ev.isEmpty()) continue;
                        String mapPid = ek.contains("GEMINI") ? "gemini"
                                : (ek.contains("GROQ") ? "groq"
                                : (ek.contains("OPENROUTER") ? "openrouter"
                                : (ek.contains("NVIDIA") ? "nvidia"
                                : (ek.contains("FAL") ? "fal"
                                : (ek.contains("REPLICATE") ? "replicate"
                                : (ek.contains("KIE") ? "kie"
                                : (ek.contains("XAI") ? "xai"
                                : (ek.contains("OPENAI") ? "openai" : ""))))))));
                        if (!mapPid.isEmpty()) {
                            List<String> mergedKs = new ArrayList<>(db.getProviderKeys(mapPid));
                            Set<String> seenKs = new HashSet<>(mergedKs);
                            boolean addedAny = false;
                            for (String s : ev.split("[,\\n]+")) {
                                String t = s.trim();
                                if (!t.isEmpty() && !seenKs.contains(t)) {
                                    mergedKs.add(t);
                                    seenKs.add(t);
                                    addedAny = true;
                                }
                            }
                            if (addedAny) {
                                db.setProviderKeys(mapPid, mergedKs);
                                provCount++;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
            rep.put("ok", true).put("providers_synced", provCount).put("platforms_synced", platCount)
                    .put("mcp_synced", mcpCount).put("google_client_synced", gClientSynced)
                    .put("companion_google_synced", companionGoogleSynced);
        } catch (Exception e) {
            try { rep.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
        }
        return rep;
    }

    private static String readSmallTextFile(File f) throws Exception {
        byte[] buf = new byte[(int) Math.min(f.length(), 200_000)];
        try (FileInputStream fis = new FileInputStream(f)) {
            int n = fis.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
        }
    }

    /**
     * Clones or downloads a GitHub/Git repository into ~/.jarvis-tools/<repo>, inspects entry scripts/docs,
     * runs optional setup command, and registers it cleanly as an on-demand Jarvis Skill.
     */
    public JSONObject installGitRepoTool(String repoUrl, String customName, String usageHint, String setupCmd) {
        JSONObject out = new JSONObject();
        try {
            String rawUrl = repoUrl == null ? "" : repoUrl.trim();
            if (!rawUrl.startsWith("https://") && !rawUrl.startsWith("http://")) {
                return out.put("ok", false).put("error", "Valid http(s) Git URL required");
            }
            String cleanBase = rawUrl.replaceAll("/+$", "").replaceAll("\\.git$", "");
            String rawRepoName = cleanBase.contains("/") ? cleanBase.substring(cleanBase.lastIndexOf('/') + 1) : "git-tool";
            String repoName = rawRepoName.replaceAll("[^a-zA-Z0-9._-]", "_");
            if (repoName.isEmpty()) repoName = "git-tool";
            String skillName = (customName != null && !customName.trim().isEmpty()) ? customName.trim() : repoName;

            String installDir;
            String readmeSnippet = "";
            String entryFiles = "";
            String setupOutput = "";
            boolean clonedViaBridge = false;

            if (!getActiveBridgeBaseUrl().isEmpty()) {
                String toolsParent = "~/.jarvis-tools";
                String cloneCmd = "mkdir -p " + toolsParent + " && if [ -d ~/projects/" + repoName + "/.git ] && [ ! -e " + toolsParent + "/" + repoName + " ]; then ln -sfn ~/projects/" + repoName + " " + toolsParent + "/" + repoName + "; elif [ -d " + toolsParent + "/" + repoName + "/.git ]; then git -C "
                        + toolsParent + "/" + repoName + " pull --ff-only || true; else git clone --depth 1 "
                        + quoteSh(rawUrl) + " " + toolsParent + "/" + repoName + "; fi && cd " + toolsParent + "/" + repoName
                        + (setupCmd != null && !setupCmd.trim().isEmpty() ? (" && " + setupCmd.trim()) : "")
                        + " && ls -la";
                JSONObject br = tryBridgeTool("run_command", new JSONObject().put("command", cloneCmd).put("timeout_sec", 300), 300_000);
                if (br != null && br.optBoolean("ok", false)) {
                    clonedViaBridge = true;
                    installDir = br.optString("cwd", "~/.jarvis-tools/" + repoName);
                    setupOutput = br.optString("output", "");
                    entryFiles = setupOutput.length() > 600 ? setupOutput.substring(0, 600) : setupOutput;
                } else {
                    installDir = new File(new File(ctx.getFilesDir(), "home/.jarvis-tools"), repoName).getAbsolutePath();
                }
            } else {
                installDir = new File(new File(ctx.getFilesDir(), "home/.jarvis-tools"), repoName).getAbsolutePath();
            }

            if (!clonedViaBridge) {
                File destRoot = new File(installDir);
                if (!destRoot.exists()) destRoot.mkdirs();
                String dlUrl = cleanBase + "/archive/refs/heads/main.zip";
                byte[] zipBytes = downloadBytesWithFallback(dlUrl, cleanBase + "/archive/refs/heads/master.zip");
                if (zipBytes == null || zipBytes.length == 0) {
                    return out.put("ok", false).put("error", "Could not download repo archive (" + rawUrl + "). Connect Termux for full `git clone`.");
                }
                String canonicalRoot = destRoot.getCanonicalPath() + File.separator;
                List<String> topEntries = new ArrayList<>();
                try (ZipInputStream zis = new ZipInputStream(new java.io.ByteArrayInputStream(zipBytes))) {
                    ZipEntry ze;
                    while ((ze = zis.getNextEntry()) != null) {
                        String nm = ze.getName();
                        int slash = nm.indexOf('/');
                        String rel = (slash >= 0 && slash + 1 < nm.length()) ? nm.substring(slash + 1) : "";
                        if (rel.isEmpty()) continue;
                        File target = new File(destRoot, rel);
                        String canonicalTarget = target.getCanonicalPath();
                        if (!canonicalTarget.startsWith(canonicalRoot)) continue;
                        if (ze.isDirectory()) {
                            target.mkdirs();
                        } else {
                            if (target.getParentFile() != null) target.getParentFile().mkdirs();
                            try (FileOutputStream fos = new FileOutputStream(target)) {
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = zis.read(buf)) > 0) fos.write(buf, 0, n);
                            }
                            if (!rel.contains("/") && topEntries.size() < 18) topEntries.add(rel);
                            if (readmeSnippet.isEmpty() && ("README.md".equalsIgnoreCase(rel) || "SKILL.md".equalsIgnoreCase(rel))) {
                                byte[] rb = new byte[(int) Math.min(target.length(), 900)];
                                try (FileInputStream fis = new FileInputStream(target)) {
                                    int rn = fis.read(rb);
                                    if (rn > 0) readmeSnippet = new String(rb, 0, rn, StandardCharsets.UTF_8).replaceAll("\\s+", " ").trim();
                                }
                            }
                        }
                    }
                }
                entryFiles = String.join(", ", topEntries);
            }

            StringBuilder instr = new StringBuilder();
            instr.append("On-demand Git tool installed from ").append(rawUrl).append(" at ").append(installDir).append(". ");
            if (usageHint != null && !usageHint.trim().isEmpty()) {
                instr.append("Purpose: ").append(usageHint.trim()).append(". ");
            }
            instr.append("Use ONLY when user asks for '").append(skillName).append("' or this capability. ");
            if (!entryFiles.isEmpty()) instr.append("Files: ").append(entryFiles).append(". ");
            if (!readmeSnippet.isEmpty()) instr.append("Docs: ").append(readmeSnippet);
            db.saveSkill(skillName, "Git Tool: " + rawUrl, instr.toString());
            db.saveMemory("Installed Git Tool: " + skillName, instr.toString(), "global", "always");

            return out.put("ok", true)
                    .put("skill_name", skillName)
                    .put("repo_url", rawUrl)
                    .put("install_dir", installDir)
                    .put("via", clonedViaBridge ? "termux_git" : "zip_archive")
                    .put("entries", entryFiles)
                    .put("setup_output", setupOutput.length() > 800 ? setupOutput.substring(0, 800) : setupOutput);
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    public JSONObject bridgePostAt(String baseUrl, String path, JSONObject body, int timeoutMs) throws Exception {
        String base = (baseUrl == null || baseUrl.trim().isEmpty())
                ? db.getSetting("termux_bridge_url", "http://127.0.0.1:18765").trim().replaceAll("/+$", "")
                : baseUrl.trim().replaceAll("/+$", "");
        URL url = new URL(base + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(2500);
        conn.setReadTimeout(timeoutMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Accept", "application/json");
        try (OutputStream os = conn.getOutputStream()) {
            os.write((body != null ? body.toString() : "{}").getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        StringBuilder sb = new StringBuilder();
        if (is != null) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String l;
                while ((l = br.readLine()) != null) sb.append(l);
            }
        }
        String raw = sb.toString().trim();
        return raw.isEmpty() ? new JSONObject().put("ok", code < 400) : new JSONObject(raw);
    }

    private JSONObject bridgePostJson(String path, JSONObject body, int timeoutMs) throws Exception {
        boolean needWake = path != null && (path.startsWith("/api/agy/run") || path.startsWith("/api/agy/login"));
        return bridgePostAt(getActiveAgyBridgeUrl(needWake), path, body, timeoutMs);
    }

    public JSONObject bridgeGetAt(String baseUrl, String path, int timeoutMs) throws Exception {
        String base = (baseUrl == null || baseUrl.trim().isEmpty())
                ? db.getSetting("termux_bridge_url", "http://127.0.0.1:18765").trim().replaceAll("/+$", "")
                : baseUrl.trim().replaceAll("/+$", "");
        URL url = new URL(base + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(2000);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("Accept", "application/json");
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        StringBuilder sb = new StringBuilder();
        if (is != null) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String l;
                while ((l = br.readLine()) != null) sb.append(l);
            }
        }
        String raw = sb.toString().trim();
        return raw.isEmpty() ? new JSONObject().put("ok", code < 400) : new JSONObject(raw);
    }

    public JSONObject bridgeGetJson(String path, int timeoutMs) throws Exception {
        return bridgeGetAt(getActiveAgyBridgeUrl(), path, timeoutMs);
    }

    public String executeBridgeMcpTool(String toolName, JSONObject args) {
        String mapped = toolName == null ? "" : toolName.trim();
        if ("jarvis_mcp_search".equals(mapped)) {
            try {
                JSONObject a = new JSONObject(args != null ? args.toString() : "{}");
                a.put("op", "search");
                return executeTool("mcp_call", a, "mcp_builtin", "mcp", new ArrayList<>());
            } catch (Exception ignored) {}
        }
        if ("jarvis_mcp_call".equals(mapped)) mapped = "mcp_call";
        else if ("jarvis_use_skill_plugin".equals(mapped)) mapped = "use_skill_plugin";
        else if ("jarvis_ffmpeg_video".equals(mapped)) mapped = "ffmpeg_video";
        else if ("jarvis_spawn_swarm".equals(mapped)) mapped = "spawn_swarm";
        else if ("jarvis_create_video".equals(mapped)) mapped = "create_video";
        else if ("jarvis_social_campaign".equals(mapped)) mapped = "social_campaign";
        else if ("jarvis_platform_action".equals(mapped)) mapped = "platform_action";
        else if ("jarvis_remove_watermark".equals(mapped)) mapped = "remove_video_watermark";
        else if ("jarvis_browser_action".equals(mapped)) mapped = "browser_action";
        return executeTool(mapped, args != null ? args : new JSONObject(), "mcp_builtin", "mcp", new ArrayList<>());
    }

    private File nativeAgyHomeDir() {
        File h = new File(ctx.getFilesDir(), "home");
        if (!h.exists()) h.mkdirs();
        return h;
    }

    private File nativeAgyBinFile() {
        return JarvisHotGate.nativeAgyBinary(ctx);
    }

    private List<File> nativeAgyCandidateTokenFiles() {
        File jHome = nativeAgyHomeDir();
        File gem = new File(jHome, ".gemini");
        File cli = new File(gem, "antigravity-cli");
        return Arrays.asList(
                new File(cli, "antigravity-oauth-token-unified"),
                new File(cli, "antigravity-oauth-token"),
                new File(gem, "jetski-standalone-oauth-token")
        );
    }

    private JSONObject readNativeAgyTokenJson() {
        for (File tf : nativeAgyCandidateTokenFiles()) {
            try {
                if (tf.isFile() && tf.length() > 2) {
                    JSONObject j = new JSONObject(readSmallTextFile(tf));
                    if (j.length() > 0) return j;
                }
            } catch (Exception ignored) {}
        }
        return new JSONObject();
    }

    private boolean isNativeAgySignedIn() {
        JSONObject t = readNativeAgyTokenJson();
        if (t.length() == 0) return false;
        JSONObject inner = t.optJSONObject("token");
        if (inner != null && (!inner.optString("refresh_token", "").isEmpty() || !inner.optString("access_token", "").isEmpty())) {
            return true;
        }
        return !t.optString("id_token_email", "").isEmpty() || !t.optString("email", "").isEmpty();
    }

    public boolean isNativeAgyReady() {
        File b = nativeAgyBinFile();
        return b.isFile() && b.canExecute() && isNativeAgySignedIn();
    }

    private String getNativeAgyEmail() {
        for (File tf : nativeAgyCandidateTokenFiles()) {
            try {
                if (!tf.isFile() || tf.length() <= 2) continue;
                JSONObject j = new JSONObject(readSmallTextFile(tf));
                String em = j.optString("id_token_email", "").trim();
                if (em.isEmpty()) em = j.optString("email", "").trim();
                if (em.isEmpty()) em = j.optString("account_email", "").trim();
                if (!em.isEmpty()) return em;
            } catch (Exception ignored) {}
        }
        return nativeAgyCache.optString("email", "");
    }

    private void applyNativeAgyEnv(Map<String, String> env) {
        File prof = ensureBuiltInEnv();
        configureShellEnv(env, new File(ctx.getCacheDir(), "tmp"), prof);
        env.put("HOME", nativeAgyHomeDir().getAbsolutePath());
        env.put("JARVIS_BRIDGE_ENV", "jarvis_builtin");
        env.put("AGY_NO_UPDATE_CHECK", "1");
    }

    private String runNativeAgyQuickCmd(int timeoutSec, String... args) {
        File bin = nativeAgyBinFile();
        if (!bin.isFile() || !bin.canExecute()) return "";
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(bin.getAbsolutePath());
            Collections.addAll(cmd, args);
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(nativeAgyHomeDir()).redirectErrorStream(true);
            applyNativeAgyEnv(pb.environment());
            Process p = pb.start();
            StringBuilder sb = new StringBuilder();
            Thread g = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String ln;
                    while ((ln = br.readLine()) != null && sb.length() < 24000) sb.append(ln).append('\n');
                } catch (Exception ignored) {}
            });
            g.start();
            boolean done = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!done) p.destroyForcibly();
            g.join(600);
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private void refreshNativeAgyStatusWorker(String targetEmail) {
        try {
            String vRaw = runNativeAgyQuickCmd(6, "--version");
            String ver = "";
            for (String ln : vRaw.split("\\r?\\n")) {
                String t = ln.replaceAll("\\u001B\\[[0-9;]*[A-Za-z]", "").trim();
                if (!t.isEmpty() && !t.contains("server_zerog") && !t.startsWith("ERROR:")) { ver = t; break; }
            }
            String mRaw = runNativeAgyQuickCmd(28, "models");
            JSONArray mods = new JSONArray();
            Pattern mp = Pattern.compile("^(gemini-[a-z0-9._-]+)\\s+(.+)$", Pattern.CASE_INSENSITIVE);
            for (String ln : mRaw.split("\\r?\\n")) {
                String cl = ln.replaceAll("\\u001B\\[[0-9;]*[A-Za-z]", "").trim();
                Matcher mm = mp.matcher(cl);
                if (mm.find()) {
                    String mid = mm.group(1).trim();
                    String[] pts = mid.split("-");
                    mods.put(new JSONObject().put("id", mid).put("name", mm.group(2).trim()).put("effort", pts[pts.length - 1]));
                }
            }
            String uRaw = runNativeAgyQuickCmd(28, "usage");
            JSONArray quotas = new JSONArray();
            Double fLeft = null, sLeft = null;
            String fRst = "", sRst = "";
            Pattern qp = Pattern.compile("^(?<group>.+?)\\s+(?<window>Five\\s*Hour|Weekly|Monthly|5h|7d)\\s+(?<pct>[0-9.]+)%\\s+left\\s*\\((?:resets?\\s+)?(?<reset>[^)]+)\\)", Pattern.CASE_INSENSITIVE);
            for (String ln : uRaw.split("\\r?\\n")) {
                String cl = ln.replaceAll("\\u001B\\[[0-9;]*[A-Za-z]", "").trim();
                if (cl.isEmpty() || cl.startsWith("ERROR:") || cl.contains("server_zerog")) continue;
                Matcher qm = qp.matcher(cl);
                if (qm.find()) {
                    String grp = qm.group("group").trim();
                    String win = qm.group("window").trim();
                    double pct = Double.parseDouble(qm.group("pct"));
                    String rst = qm.group("reset").trim();
                    String kind = (win.toLowerCase().contains("five") || win.toLowerCase().contains("5h")) ? "five_hour"
                            : ((win.toLowerCase().contains("week") || win.toLowerCase().contains("7d")) ? "seven_day" : "other");
                    quotas.put(new JSONObject().put("group", grp).put("window", win).put("kind", kind).put("percent_left", pct).put("resets_at", rst));
                    if ("five_hour".equals(kind) && (fLeft == null || grp.toLowerCase().startsWith("gemini"))) { fLeft = pct; fRst = rst; }
                    if ("seven_day".equals(kind) && (sLeft == null || grp.toLowerCase().startsWith("gemini"))) { sLeft = pct; sRst = rst; }
                }
            }
            synchronized (nativeAgyLock) {
                JSONObject cache = new JSONObject();
                cache.put("fetched_at", System.currentTimeMillis() / 1000.0);
                cache.put("email", targetEmail);
                cache.put("version", ver.isEmpty() ? nativeAgyCache.optString("version", "1.6.1") : ver);
                if (mods.length() > 0) cache.put("models", mods);
                else if (nativeAgyCache.has("models")) cache.put("models", nativeAgyCache.optJSONArray("models"));
                JSONObject usage = new JSONObject();
                if (quotas.length() > 0) {
                    usage.put("quotas", quotas);
                    if (fLeft != null) usage.put("five_hour_left", fLeft);
                    usage.put("five_hour_reset", fRst);
                    if (sLeft != null) usage.put("seven_day_left", sLeft);
                    usage.put("seven_day_reset", sRst);
                    cache.put("usage", usage);
                } else if (nativeAgyCache.has("usage")) {
                    cache.put("usage", nativeAgyCache.optJSONObject("usage"));
                }
                nativeAgyCache = cache;
                nativeAgyCacheAt = System.currentTimeMillis();
            }
        } catch (Exception ignored) {
        } finally {
            nativeAgyRefreshing = false;
        }
    }

    private JSONArray defaultNativeAgyModels() {
        JSONArray a = new JSONArray();
        try {
            a.put(new JSONObject().put("id", "gemini-4-hydrogen-xhigh").put("name", "Gemini 4.5 Pro (Hydrogen xHigh)").put("effort", "xhigh"));
            a.put(new JSONObject().put("id", "gemini-4-hydrogen-high").put("name", "Gemini 4.5 Pro (Hydrogen High)").put("effort", "high"));
            a.put(new JSONObject().put("id", "gemini-4-hydrogen-medium").put("name", "Gemini 4.5 Pro (Hydrogen Medium)").put("effort", "medium"));
            a.put(new JSONObject().put("id", "gemini-helium-flash").put("name", "Gemini 4 Flash (Helium)").put("effort", "high"));
        } catch (Exception ignored) {}
        return a;
    }

    private JSONArray listNativeAgyAccounts() {
        JSONArray out = new JSONArray();
        try {
            String cur = getNativeAgyEmail().toLowerCase(Locale.US);
            File profDir = new File(nativeAgyHomeDir(), ".gemini/antigravity-cli/profiles");
            File[] subs = profDir.isDirectory() ? profDir.listFiles() : null;
            Set<String> seen = new HashSet<>();
            if (subs != null) {
                for (File d : subs) {
                    if (!d.isDirectory()) continue;
                    File tj = new File(d, "jetski_token.json");
                    if (!tj.isFile()) continue;
                    try {
                        JSONObject j = new JSONObject(readSmallTextFile(tj));
                        String em = j.optString("id_token_email", j.optString("email", "")).trim();
                        if (!em.isEmpty() && seen.add(em.toLowerCase(Locale.US))) {
                            out.put(new JSONObject().put("id", em.toLowerCase(Locale.US)).put("email", em)
                                    .put("name", em.split("@")[0]).put("source", "jarvis")
                                    .put("active", em.toLowerCase(Locale.US).equals(cur)));
                        }
                    } catch (Exception ignored) {}
                }
            }
            if (!cur.isEmpty() && seen.add(cur)) {
                out.put(new JSONObject().put("id", cur).put("email", getNativeAgyEmail())
                        .put("name", cur.split("@")[0]).put("source", "jarvis").put("active", true));
            }
        } catch (Exception ignored) {}
        return out;
    }

    private JSONObject getNativeAgyStatusObj(boolean forceRefresh) {
        JSONObject out = new JSONObject();
        try {
            File bin = nativeAgyBinFile();
            boolean installed = bin.isFile() && bin.canExecute();
            boolean signed = installed && isNativeAgySignedIn();
            String email = signed ? getNativeAgyEmail() : "";
            long ageMs = System.currentTimeMillis() - nativeAgyCacheAt;
            if (installed && signed && !nativeAgyRefreshing && (forceRefresh || ageMs > 90_000L || !email.equals(nativeAgyCache.optString("email", "")))) {
                nativeAgyRefreshing = true;
                final String targetEm = email;
                fastPool.submit(() -> refreshNativeAgyStatusWorker(targetEm));
            }
            JSONObject u = nativeAgyCache.optJSONObject("usage");
            JSONArray mods = nativeAgyCache.optJSONArray("models");
            if ((mods == null || mods.length() == 0) && installed && signed) mods = defaultNativeAgyModels();
            out.put("ok", true)
                    .put("installed", installed)
                    .put("connected", signed)
                    .put("backend_mode", "jarvis_builtin")
                    .put("agy_bin", installed ? bin.getAbsolutePath() : "")
                    .put("agy_version", nativeAgyCache.optString("version", installed ? "native" : ""))
                    .put("version", nativeAgyCache.optString("version", installed ? "native" : ""))
                    .put("email", email)
                    .put("tier_name", email.isEmpty() ? "" : "Google AI Pro")
                    .put("active_model", "gemini-4-hydrogen-xhigh")
                    .put("models", mods != null ? mods : new JSONArray())
                    .put("accounts", listNativeAgyAccounts())
                    .put("quotas", u != null && u.has("quotas") ? u.optJSONArray("quotas") : new JSONArray())
                    .put("five_hour_left", u != null && u.has("five_hour_left") ? u.opt("five_hour_left") : JSONObject.NULL)
                    .put("five_hour_reset", u != null ? u.optString("five_hour_reset", "") : "")
                    .put("seven_day_left", u != null && u.has("seven_day_left") ? u.opt("seven_day_left") : JSONObject.NULL)
                    .put("seven_day_reset", u != null ? u.optString("seven_day_reset", "") : "");
        } catch (Exception e) {
            try { out.put("ok", false).put("installed", false).put("connected", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
        }
        return out;
    }

    private void syncNativeAgyMcpConfig(JSONArray mcpSyncEntries) {
        try {
            File jHome = nativeAgyHomeDir();
            String mcpUrl = (browserBridge != null) ? browserBridge.getLocalMcpUrl() : "";
            if (mcpUrl == null || mcpUrl.isEmpty()) return;
            File[] targets = {
                    new File(jHome, ".gemini/config/mcp_config.json"),
                    new File(jHome, ".gemini/antigravity/mcp_config.json")
            };
            for (File cfgPath : targets) {
                try {
                    if (cfgPath.getParentFile() != null) cfgPath.getParentFile().mkdirs();
                    JSONObject data = new JSONObject();
                    if (cfgPath.isFile() && cfgPath.length() > 0) {
                        try { data = new JSONObject(readSmallTextFile(cfgPath)); } catch (Exception ignored) { data = new JSONObject(); }
                    }
                    JSONObject servers = data.optJSONObject("mcpServers");
                    if (servers == null) servers = new JSONObject();
                    servers.put("jarvis_os", new JSONObject().put("serverUrl", mcpUrl).put("disabled", false));
                    if (mcpSyncEntries != null) {
                        for (int i = 0; i < Math.min(40, mcpSyncEntries.length()); i++) {
                            JSONObject ent = mcpSyncEntries.optJSONObject(i);
                            if (ent == null) continue;
                            String sid = ent.optString("id", "").trim();
                            String tr = ent.optString("transport", "http").trim().toLowerCase(Locale.US);
                            String cu = ent.optString("command_or_url", "").trim();
                            String tok = ent.optString("token", "").trim();
                            if (sid.isEmpty() || cu.isEmpty() || "builtin".equals(tr)) continue;
                            if ("http".equals(tr) && (cu.startsWith("http://") || cu.startsWith("https://"))) {
                                if (tok.isEmpty() && !"none".equals(ent.optString("auth_type", "none"))) continue;
                                JSONObject rec = new JSONObject().put("serverUrl", cu).put("disabled", false);
                                if (!tok.isEmpty()) rec.put("headers", new JSONObject().put("Authorization", "Bearer " + tok));
                                servers.put(sid, rec);
                            }
                        }
                    }
                    data.put("mcpServers", servers);
                    String newJson = data.toString(2);
                    String oldJson = cfgPath.isFile() ? readSmallTextFile(cfgPath) : "";
                    if (!newJson.equals(oldJson)) {
                        try (FileOutputStream fos = new FileOutputStream(cfgPath)) {
                            fos.write(newJson.getBytes(StandardCharsets.UTF_8));
                        }
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    private JSONObject startNativeAgyLoginObj(boolean addAccount) {
        JSONObject out = new JSONObject();
        try {
            File bin = nativeAgyBinFile();
            if (!bin.isFile() || !bin.canExecute()) return out.put("ok", false).put("error", "Native agy binary not installed");
            if (isNativeAgySignedIn()) {
                snapshotNativeAgyAccountObj();
                if (!addAccount) return out.put("ok", true).put("already_connected", true).put("email", getNativeAgyEmail());
            }
            if (nativeAgyLoginProc != null) {
                try { nativeAgyLoginProc.destroyForcibly(); } catch (Exception ignored) {}
                nativeAgyLoginProc = null;
            }
            File stubDir = new File(ctx.getCacheDir(), "agy_login_stub_" + System.currentTimeMillis());
            stubDir.mkdirs();
            String shPath = "/system/bin/sh";
            for (String tn : new String[]{"termux-open-url", "xdg-open", "am"}) {
                File f = new File(stubDir, tn);
                try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(("#!" + shPath + "\nexit 0\n").getBytes(StandardCharsets.UTF_8)); }
                f.setExecutable(true, true);
            }
            ProcessBuilder pb = new ProcessBuilder(bin.getAbsolutePath(), "login").directory(nativeAgyHomeDir()).redirectErrorStream(true);
            applyNativeAgyEnv(pb.environment());
            pb.environment().put("PATH", stubDir.getAbsolutePath() + ":" + pb.environment().get("PATH"));
            Process p = pb.start();
            nativeAgyLoginProc = p;
            nativeAgyLoginState = new JSONObject().put("pending", true).put("done", false).put("ok", false).put("email", "");
            final String[] urlHolder = {""};
            final Object urlWait = new Object();
            new Thread(() -> {
                StringBuilder buf = new StringBuilder();
                boolean sentEnter = false;
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String ln;
                    Pattern op = Pattern.compile("https://accounts\\.google\\.com/o/oauth2/auth[^\\s\"'<>]+");
                    while ((ln = br.readLine()) != null) {
                        String cl = ln.replaceAll("\\u001B\\[[0-9;]*[A-Za-z]", "");
                        buf.append(cl).append('\n');
                        if (!sentEnter && (cl.contains("Google OAuth") || cl.contains("Select login method"))) {
                            sentEnter = true;
                            try { p.getOutputStream().write("\n".getBytes(StandardCharsets.UTF_8)); p.getOutputStream().flush(); } catch (Exception ignored) {}
                        }
                        Matcher m = op.matcher(buf.toString().replaceAll("\\r?\\n[ ]*", ""));
                        if (m.find() && urlHolder[0].isEmpty()) {
                            urlHolder[0] = m.group(0);
                            synchronized (urlWait) { urlWait.notifyAll(); }
                        }
                    }
                    int rc = p.waitFor();
                    boolean okDone = (rc == 0) || isNativeAgySignedIn();
                    if (okDone) { snapshotNativeAgyAccountObj(); nativeAgyCacheAt = 0L; }
                    nativeAgyLoginState = new JSONObject().put("pending", false).put("done", true).put("ok", okDone)
                            .put("email", okDone ? getNativeAgyEmail() : "").put("error", okDone ? "" : "Sign-in cancelled");
                } catch (Exception ex) {
                    try { nativeAgyLoginState = new JSONObject().put("pending", false).put("done", true).put("ok", false).put("error", String.valueOf(ex.getMessage())); } catch (Exception ignored) {}
                } finally {
                    synchronized (urlWait) { urlWait.notifyAll(); }
                }
            }, "jarvis-nat-agy-login").start();
            synchronized (urlWait) { if (urlHolder[0].isEmpty()) urlWait.wait(14000); }
            if (!urlHolder[0].isEmpty()) {
                return out.put("ok", true).put("already_connected", false).put("mode", "loopback_auto")
                        .put("backend_mode", "jarvis_builtin").put("login_url", urlHolder[0]);
            }
            return out.put("ok", false).put("error", "Could not capture OAuth URL from native `agy login`");
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    private JSONObject snapshotNativeAgyAccountObj() {
        try {
            JSONObject tok = readNativeAgyTokenJson();
            if (tok.length() == 0) return new JSONObject().put("ok", false).put("error", "No active Native AGY account");
            String em = getNativeAgyEmail();
            if (em.isEmpty()) em = "account_" + (System.currentTimeMillis() / 1000L);
            String aid = em.toLowerCase(Locale.US).replaceAll("[^a-z0-9@._-]+", "_");
            File pd = new File(nativeAgyHomeDir(), ".gemini/antigravity-cli/profiles/" + aid);
            pd.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(new File(pd, "jetski_token.json"))) {
                fos.write(tok.toString(2).getBytes(StandardCharsets.UTF_8));
            }
            return new JSONObject().put("ok", true).put("email", em).put("accounts", listNativeAgyAccounts());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private boolean isBridgeAgyConnected(String bridgeUrl) {
        if (bridgeUrl == null || bridgeUrl.isEmpty()) return false;
        try {
            JSONObject st = bridgeGetAt(bridgeUrl, "/api/agy/status", 3500);
            return st.optBoolean("installed", false) && st.optBoolean("connected", false);
        } catch (Exception ignored) {
            return false;
        }
    }

    public String getAgyStatusJson(boolean forceRefresh) {
        try {
            boolean preferBuiltin = "1".equals(db.getSetting("prefer_builtin_agy", "0"));
            String activeB = getActiveAgyBridgeUrl(false);
            if (preferBuiltin && JarvisHotGate.isNativeAgyInstalled(ctx)) {
                return getNativeAgyStatusObj(forceRefresh).toString();
            }
            if (!activeB.isEmpty()) {
                JSONObject st = bridgeGetAt(activeB, "/api/agy/status" + (forceRefresh ? "?refresh=1" : ""), forceRefresh ? 12000 : 8000);
                if (st.optString("error", "").startsWith("Unknown GET")) {
                    if (ensureOldTermuxBridgeUpgraded(activeB)) {
                        Thread.sleep(1300);
                        activeB = getActiveAgyBridgeUrl(false);
                        st = bridgeGetAt(activeB, "/api/agy/status" + (forceRefresh ? "?refresh=1" : ""), forceRefresh ? 12000 : 8000);
                    }
                }
                if (st.optBoolean("connected", false) || !JarvisHotGate.isNativeAgyInstalled(ctx)) {
                    st.put("backend_mode", "termux_isolated");
                    return st.toString();
                }
            }
            if (JarvisHotGate.isNativeAgyInstalled(ctx)) {
                return getNativeAgyStatusObj(forceRefresh).toString();
            }
            if (forceRefresh) {
                activeB = getActiveAgyBridgeUrl(true);
                if (!activeB.isEmpty()) {
                    JSONObject st = bridgeGetAt(activeB, "/api/agy/status?refresh=1", 12000);
                    st.put("backend_mode", "termux_isolated");
                    return st.toString();
                }
            }
            return new JSONObject().put("ok", false).put("installed", false).put("connected", false)
                    .put("error", "No AGY engine connected. Tap Install Native agy (In-App) or Start Termux Bridge.").toString();
        } catch (Exception e) {
            if (JarvisHotGate.isNativeAgyInstalled(ctx)) {
                return getNativeAgyStatusObj(forceRefresh).toString();
            }
            try {
                return new JSONObject().put("ok", false).put("installed", false).put("connected", false)
                        .put("error", String.valueOf(e.getMessage())).toString();
            } catch (Exception ignored) { return "{\"ok\":false,\"connected\":false}"; }
        }
    }

    public String startAgyBrowserLoginJson(boolean addAccount) {
        try {
            String activeB = getActiveAgyBridgeUrl(false);
            if (!activeB.isEmpty() && (!"1".equals(db.getSetting("prefer_builtin_agy", "0")) || !JarvisHotGate.isNativeAgyInstalled(ctx))) {
                JSONObject st = bridgeGetAt(activeB, "/api/agy/status", 2500);
                if (st.optBoolean("installed", false)) {
                    return bridgePostAt(activeB, "/api/agy/login", new JSONObject().put("add", addAccount).put("add_account", addAccount), 16000).toString();
                }
            }
            if (JarvisHotGate.isNativeAgyInstalled(ctx)) {
                return startNativeAgyLoginObj(addAccount).toString();
            }
            return bridgePostJson("/api/agy/login", new JSONObject().put("add", addAccount).put("add_account", addAccount), 16000).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    public String getAgyLoginStatusJson() {
        try {
            if (nativeAgyLoginProc != null || nativeAgyLoginState.optBoolean("pending", false) || nativeAgyLoginState.optBoolean("done", false)) {
                JSONObject st = new JSONObject(nativeAgyLoginState.toString());
                st.put("ok", true);
                st.put("connected", isNativeAgySignedIn());
                if (st.optBoolean("connected") && st.optString("email", "").isEmpty()) st.put("email", getNativeAgyEmail());
                return st.toString();
            }
            if (getActiveBridgeBaseUrl().isEmpty()) {
                return "{\"ok\":false,\"pending\":false,\"error\":\"Bridge offline\"}";
            }
            return bridgeGetJson("/api/agy/login/status", 5000).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    public String submitAgyAuthCodeJson(String code) {
        try {
            String raw = code == null ? "" : code.trim();
            if (raw.startsWith("http://localhost:") || raw.startsWith("http://127.0.0.1:")) {
                HttpURLConnection hc = (HttpURLConnection) new URL(raw).openConnection();
                hc.setConnectTimeout(4000);
                hc.setReadTimeout(6000);
                hc.getResponseCode();
                Thread.sleep(500);
                if (JarvisHotGate.isNativeAgyInstalled(ctx) && isNativeAgySignedIn()) {
                    return new JSONObject().put("ok", true).put("connected", true).put("email", getNativeAgyEmail())
                            .put("status", getNativeAgyStatusObj(true)).toString();
                }
            }
            if (nativeAgyLoginProc != null) {
                Matcher m = Pattern.compile("[?&]code=([^&\\s\"'<>]+)").matcher(raw);
                String cStr = m.find() ? java.net.URLDecoder.decode(m.group(1), "UTF-8") : raw;
                if (!cStr.isEmpty()) {
                    nativeAgyLoginProc.getOutputStream().write((cStr + "\n").getBytes(StandardCharsets.UTF_8));
                    nativeAgyLoginProc.getOutputStream().flush();
                    Thread.sleep(1500);
                    return new JSONObject().put("ok", isNativeAgySignedIn()).put("connected", isNativeAgySignedIn())
                            .put("email", getNativeAgyEmail()).put("status", getNativeAgyStatusObj(true)).toString();
                }
            }
            return bridgePostJson("/api/agy/login/code", new JSONObject().put("code", raw), 20000).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    public String switchAgyAccountJson(String emailOrId) {
        try {
            String activeB = getActiveAgyBridgeUrl(false);
            if (activeB.isEmpty() && JarvisHotGate.isNativeAgyInstalled(ctx)) {
                String ql = emailOrId == null ? "" : emailOrId.trim().toLowerCase(Locale.US);
                File src = new File(nativeAgyHomeDir(), ".gemini/antigravity-cli/profiles/" + ql.replaceAll("[^a-z0-9@._-]+", "_") + "/jetski_token.json");
                if (!src.isFile()) return "{\"ok\":false,\"error\":\"Account profile not found\"}";
                snapshotNativeAgyAccountObj();
                String payload = readSmallTextFile(src);
                List<File> tfs = nativeAgyCandidateTokenFiles();
                for (int i = 0; i < tfs.size(); i++) {
                    File tf = tfs.get(i);
                    if (i == tfs.size() - 1 || tf.exists()) {
                        if (tf.getParentFile() != null) tf.getParentFile().mkdirs();
                        try (FileOutputStream fos = new FileOutputStream(tf)) { fos.write(payload.getBytes(StandardCharsets.UTF_8)); }
                    }
                }
                nativeAgyCacheAt = 0L;
                JSONObject st = getNativeAgyStatusObj(true);
                return new JSONObject().put("ok", true).put("email", st.optString("email", "")).put("status", st).toString();
            }
            return bridgePostJson("/api/agy/account/switch", new JSONObject().put("email", emailOrId == null ? "" : emailOrId), 12000).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    public String snapshotAgyAccountJson() {
        try {
            String activeB = getActiveAgyBridgeUrl(false);
            if (activeB.isEmpty() && JarvisHotGate.isNativeAgyInstalled(ctx)) {
                return snapshotNativeAgyAccountObj().toString();
            }
            return bridgePostJson("/api/agy/account/snapshot", new JSONObject(), 8000).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    public String deleteAgyAccountJson(String emailOrId) {
        try {
            String activeB = getActiveAgyBridgeUrl(false);
            if (activeB.isEmpty() && JarvisHotGate.isNativeAgyInstalled(ctx)) {
                String ql = emailOrId == null ? "" : emailOrId.trim().toLowerCase(Locale.US);
                File pd = new File(nativeAgyHomeDir(), ".gemini/antigravity-cli/profiles/" + ql.replaceAll("[^a-z0-9@._-]+", "_"));
                deleteRecursive(pd);
                return new JSONObject().put("ok", true).put("accounts", listNativeAgyAccounts()).toString();
            }
            return bridgePostJson("/api/agy/account/delete", new JSONObject().put("email", emailOrId == null ? "" : emailOrId), 8000).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] ch = f.isDirectory() ? f.listFiles() : null;
        if (ch != null) for (File c : ch) deleteRecursive(c);
        f.delete();
    }

    private static String thinkLevelToAgyEffort(String lvl, String agyModel) {
        String m = agyModel == null ? "" : agyModel.trim().toLowerCase();
        // Agy CLI rejects --effort when the model ID already specifies its tier suffix (-xhigh/-high/-medium/-low).
        if (m.endsWith("-xhigh") || m.endsWith("-high") || m.endsWith("-medium") || m.endsWith("-low") || m.endsWith("-max")) {
            return "";
        }
        String s = lvl == null ? "" : lvl.trim().toLowerCase();
        if (s.contains("xhigh") || s.contains("extra")) return "xhigh";
        if (s.contains("high")) return "high";
        if (s.contains("low")) return "low";
        if (s.contains("med")) return "medium";
        return "";
    }

    private String buildAgyRecentHistoryContext(String threadId, int maxTurns) {
        try {
            JSONArray msgs = db.getMessages(threadId);
            if (msgs == null || msgs.length() <= 1) return "";
            int end = msgs.length() - 1; // exclude just-added user turn
            int start = Math.max(0, end - maxTurns);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < end; i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "");
                if (!"user".equals(role) && !"assistant".equals(role)) continue;
                String txt = m.optString("content", "").replaceAll("\\s+", " ").trim();
                if (txt.isEmpty()) continue;
                if (txt.length() > 320) txt = txt.substring(0, 320) + "...";
                sb.append("user".equals(role) ? "User: " : "Assistant: ").append(txt).append("\n");
            }
            if (sb.length() == 0) return "";
            return "[Recent Conversation Memory]\n" + sb + "\n";
        } catch (Exception ignored) {
            return "";
        }
    }

    private JSONObject tryRunViaNativeAgy(String threadId, String promptStr, String mappedModel, String effort,
                                           String savedConvId, JSONArray mcpSyncEntries, String turnMsgId, long t0,
                                           TurnProgressListener progressListener) {
        File bin = nativeAgyBinFile();
        if (!bin.isFile() || !bin.canExecute() || !isNativeAgySignedIn()) return null;
        try {
            syncNativeAgyMcpConfig(mcpSyncEntries);
            String usedModel = (mappedModel == null || mappedModel.isEmpty() || "auto".equals(mappedModel))
                    ? "gemini-4-hydrogen-xhigh" : mappedModel;
            JSONArray uiSteps = new JSONArray();
            List<String> completedSteps = new ArrayList<>();
            List<String> editedFiles = new ArrayList<>();
            StringBuilder thoughtAgg = new StringBuilder();
            String finalText = "";
            int tokIn = 0, tokOut = 0;
            boolean ok = false;
            String errStr = "";

            for (int attempt = 0; attempt < 2 && !cancelled; attempt++) {
                String convId = (attempt == 0) ? savedConvId : "";
                List<String> cmd = new ArrayList<>(Arrays.asList(
                        bin.getAbsolutePath(), "--no-server", "-p", promptStr,
                        "--output-format", "stream-json", "--mode", "accept-edits",
                        "--dangerously-skip-permissions", "--model", usedModel
                ));
                if (effort != null && !effort.isEmpty()) { cmd.add("--effort"); cmd.add(effort); }
                if (convId != null && !convId.isEmpty()) { cmd.add("--conversation"); cmd.add(convId); }

                File workDir = resolveDefaultCwd();
                if (!workDir.isDirectory()) workDir = nativeAgyHomeDir();
                ProcessBuilder pb = new ProcessBuilder(cmd).directory(workDir);
                applyNativeAgyEnv(pb.environment());
                Process proc = pb.start();
                activeNativeAgyProc = proc;
                try { proc.getOutputStream().close(); } catch (Exception ignored) {}

                StringBuilder agg = new StringBuilder();
                StringBuilder stderrSb = new StringBuilder();
                Thread errT = new Thread(() -> {
                    try (BufferedReader ebr = new BufferedReader(new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
                        String el;
                        while ((el = ebr.readLine()) != null && stderrSb.length() < 4000) stderrSb.append(el).append('\n');
                    } catch (Exception ignored) {}
                }, "jarvis-nat-agy-err");
                errT.start();

                uiSteps = new JSONArray();
                completedSteps = new ArrayList<>();
                editedFiles = new ArrayList<>();
                thoughtAgg = new StringBuilder();
                String cid = convId == null ? "" : convId;
                JSONObject fres = new JSONObject();

                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String ln;
                    while ((ln = br.readLine()) != null && !cancelled) {
                        String s = ln.trim();
                        if (s.isEmpty() || s.contains("server_zerog") || !s.startsWith("{")) continue;
                        try {
                            JSONObject obj = new JSONObject(s);
                            String ev = obj.optString("event", obj.optString("type", ""));
                            if ("init".equals(ev)) {
                                String ncid = obj.optString("conversation_id", obj.optJSONObject("init") != null ? obj.optJSONObject("init").optString("conversation_id", "") : "");
                                if (!ncid.isEmpty()) cid = ncid;
                                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "thinking").put("step", 1).put("model", usedModel));
                            } else if ("step_update".equals(ev) && obj.optJSONObject("step_update") != null) {
                                JSONObject su = obj.getJSONObject("step_update");
                                String st = su.optString("step_type", "").toLowerCase(Locale.US);
                                String dt = su.optString("text_delta", "");
                                JSONObject pr = su.optJSONObject("planner_response");
                                if (pr != null) {
                                    String prTh = pr.optString("thought", "");
                                    String prTx = pr.optString("response", pr.optString("modified_response", ""));
                                    if (!prTh.isEmpty()) {
                                        thoughtAgg.append(prTh).append("\n");
                                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "thought").put("text", prTh.length() > 360 ? prTh.substring(0, 360) : prTh));
                                    }
                                    if (!prTx.isEmpty() && agg.length() == 0) {
                                        agg.append(prTx);
                                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "delta").put("text", prTx));
                                    }
                                }
                                if (st.contains("think") || st.contains("thought") || !su.optString("thinking", "").isEmpty() || !su.optString("thought", "").isEmpty()) {
                                    String thT = !dt.isEmpty() ? dt : su.optString("thought", su.optString("thinking", ""));
                                    if (!thT.isEmpty()) {
                                        thoughtAgg.append(thT).append("\n");
                                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "thought").put("text", thT.length() > 360 ? thT.substring(0, 360) : thT));
                                    }
                                } else if (("agent_response".equals(st) || "planner_response".equals(st) || "response".equals(st)) && !dt.isEmpty()) {
                                    agg.append(dt);
                                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "delta").put("text", dt));
                                } else {
                                    String tn = su.optString("tool_name", su.optJSONObject("tool_call") != null ? su.optJSONObject("tool_call").optString("name", "") : su.optString("name", st));
                                    if (tn.isEmpty()) tn = "tool";
                                    JSONObject ta = su.optJSONObject("arguments");
                                    if (ta == null && su.optJSONObject("tool_call") != null) ta = su.optJSONObject("tool_call").optJSONObject("arguments");
                                    if (ta == null) ta = new JSONObject();
                                    String sv = su.optString("state", su.optString("status", "")).toUpperCase(Locale.US);
                                    JSONObject tro = su.optJSONObject("tool_result");
                                    if ("DONE".equals(sv) || "COMPLETED".equals(sv) || "SUCCESS".equals(sv) || "ERROR".equals(sv) || tro != null) {
                                        String pv = tro != null ? tro.optString("output", "") : su.optString("output", su.optString("result", dt));
                                        String pvs = pv.length() > 420 ? pv.substring(0, 420) : pv;
                                        completedSteps.add(tn);
                                        uiSteps.put(new JSONObject().put("tool", tn).put("ok", !"ERROR".equals(sv)).put("args", ta).put("output", pv.length() > 2400 ? pv.substring(0, 2400) : pv).put("preview", pvs));
                                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "tool_done").put("tool", tn).put("ok", !"ERROR".equals(sv)).put("args", ta).put("preview", pvs));
                                    } else {
                                        emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "tool_start").put("tool", tn).put("args", ta));
                                    }
                                }
                            } else if (("text_delta".equals(ev) || "delta".equals(ev)) && !obj.optString("text", "").isEmpty()) {
                                String td = obj.getString("text");
                                agg.append(td);
                                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "delta").put("text", td));
                            } else if ("result".equals(ev) && obj.optJSONObject("result") != null) {
                                fres = obj.getJSONObject("result");
                            }
                        } catch (Exception ignored) {}
                    }
                }
                int rc = proc.waitFor();
                try { errT.join(500); } catch (Exception ignored) {}
                if (activeNativeAgyProc == proc) activeNativeAgyProc = null;

                JSONObject u = fres.optJSONObject("usage");
                tokIn = u != null ? u.optInt("input_tokens", u.optInt("prompt_tokens", 0)) : 0;
                tokOut = u != null ? u.optInt("output_tokens", u.optInt("completion_tokens", 0)) : 0;
                String rawResp = fres.optString("response", agg.toString()).trim();
                finalText = rawResp.replaceAll("(?is)<think(?:ing|ought)?>[\\s\\S]*?(?:</think(?:ing|ought)?>|$)", "").trim();
                errStr = fres.optString("error", stderrSb.toString().trim());
                ok = !"ERROR".equals(fres.optString("status", "")) && (rc == 0 || !finalText.isEmpty());
                String resConv = fres.optString("conversation_id", cid);
                if (ok && !resConv.isEmpty()) db.setSetting("agy_conv:" + threadId, resConv);
                if (cancelled || ok || !finalText.isEmpty()) break;
                if (convId != null && !convId.isEmpty() && attempt == 0 && errStr.toLowerCase(Locale.US).contains("conversation")) {
                    db.setSetting("agy_conv:" + threadId, "");
                    continue;
                }
                break;
            }
            if (cancelled) return null;
            if (!ok && finalText.isEmpty()) {
                if (!errStr.isEmpty() && !"0".equals(db.getSetting("auto_switch_enabled", "1"))) return null;
                finalText = "Native Antigravity error: " + errStr;
            }
            long elapsed = System.currentTimeMillis() - t0;
            String goalShort = storedGoalSnippet(threadId);
            String digestSummary = finalText.replaceAll("\\s+", " ").trim();
            if (digestSummary.length() > 140) digestSummary = digestSummary.substring(0, 140);
            db.saveTaskCheckpoint(threadId, goalShort, "Completed", "Goal: " + goalShort + " | Outcome: " + digestSummary, completedSteps, editedFiles);
            return db.addMessageWithUsage(threadId, "assistant", finalText, thoughtAgg.toString().trim(), elapsed,
                    null, null, new JSONArray(editedFiles), uiSteps, "antigravity", usedModel, turnMsgId, tokIn, tokOut);
        } catch (Exception ex) {
            activeNativeAgyProc = null;
            return null;
        }
    }

    private String storedGoalSnippet(String threadId) {
        try {
            JSONObject cp = db.getTaskCheckpoint(threadId);
            String g = cp.optString("goal", "").trim();
            if (g.length() > 90) g = g.substring(0, 90);
            return g;
        } catch (Exception ignored) { return ""; }
    }

    private JSONObject tryRunViaAntigravityBridge(String threadId, String storedUserText, String activeModel,
                                                 String turnMsgId, long t0, TurnProgressListener progressListener) {
        try {
            boolean preferBuiltin = "1".equals(db.getSetting("prefer_builtin_agy", "0"));
            String activeB = preferBuiltin ? "" : getActiveAgyBridgeUrl(false);
            if (!activeB.isEmpty()) {
                try {
                    JSONObject hPre = bridgeGetAt(activeB, "/api/health", 600);
                    if ("jarvis-termux-bridge".equals(hPre.optString("app"))
                            && !"antigem".equals(hPre.optString("env"))
                            && !BRIDGE_VERSION.equals(hPre.optString("bridge_version"))) {
                        ensureOldTermuxBridgeUpgraded(activeB);
                        String refreshed = getActiveAgyBridgeUrl(false);
                        if (!refreshed.isEmpty()) activeB = refreshed;
                    }
                } catch (Exception ignored) {}
            }
            if ((activeB.isEmpty() || !isBridgeAgyConnected(activeB)) && isNativeAgyReady()) {
                activeB = "";
            } else if (activeB.isEmpty() && !isNativeAgyReady()) {
                activeB = getActiveAgyBridgeUrl(true);
            }
            final String jobBridgeUrl = activeB;
            activeAgyBridgeUrl = jobBridgeUrl;
            boolean useNative = jobBridgeUrl.isEmpty() && isNativeAgyReady();
            JSONObject st = useNative ? getNativeAgyStatusObj(false)
                    : (!jobBridgeUrl.isEmpty() ? bridgeGetAt(jobBridgeUrl, "/api/agy/status", 5000) : new JSONObject());
            if (!st.optBoolean("installed", false) || !st.optBoolean("connected", false)) {
                if ("antigravity".equals(db.getSetting("active_provider", "")) || activeModel.startsWith("gemini-4-hydrogen") || activeModel.startsWith("gemini-helium")) {
                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                            .put("text", "Antigravity CLI not signed in — switching to BYOK API cascade..."));
                }
                return null;
            }
            int h5 = st.isNull("five_hour_left") ? 100 : st.optInt("five_hour_left", 100);
            int d7 = st.isNull("seven_day_left") ? 100 : st.optInt("seven_day_left", 100);
            if (h5 <= 0 || d7 <= 0) {
                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                        .put("text", "Antigravity quota at 0% (5h:" + h5 + "% / 7d:" + d7 + "%) — switching to BYOK API cascade..."));
                return null;
            }

            String mappedModel = (activeModel != null && (activeModel.startsWith("gemini-4-hydrogen") || activeModel.startsWith("gemini-helium")))
                    ? activeModel : "";
            String historyDigest = buildAgyRecentHistoryContext(threadId, 10);

            if (useNative) {
                String savedConv = db.getSetting("agy_conv:" + threadId, "").trim();
                StringBuilder promptNat = new StringBuilder();
                if (savedConv.isEmpty() && !historyDigest.isEmpty()) promptNat.append(historyDigest);
                promptNat.append(storedUserText == null ? "" : storedUserText);
                String lang = db.getSetting("ai_reply_language", "english");
                if (!lang.isEmpty() && !"english".equalsIgnoreCase(lang)) {
                    promptNat.append("\n[Reply language preference: ").append(lang).append("]");
                }
                JSONArray mcpSyncNat = new JSONArray();
                try {
                    JSONArray allMcps = db.listEnabledNonBuiltinMcpServers();
                    for (int i = 0; i < allMcps.length() && mcpSyncNat.length() < 40; i++) {
                        JSONObject m = allMcps.optJSONObject(i);
                        if (m == null || !m.optBoolean("enabled", false) || "builtin".equals(m.optString("transport", ""))) continue;
                        String msid = m.optString("id", "");
                        String mtok = db.getMcpAuthToken(msid);
                        if ("http".equals(m.optString("transport", "http")) && mtok.isEmpty() && !"none".equals(m.optString("auth_type", "none"))) continue;
                        mcpSyncNat.put(new JSONObject().put("id", msid).put("transport", m.optString("transport", "http"))
                                .put("auth_type", m.optString("auth_type", "none"))
                                .put("command_or_url", m.optString("command_or_url", "")).put("token", mtok));
                    }
                } catch (Exception ignored) {}
                String effMod = mappedModel.isEmpty() ? "gemini-4-hydrogen-xhigh" : mappedModel;
                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "thinking").put("step", 1).put("model", effMod));
                return tryRunViaNativeAgy(threadId, promptNat.toString(), effMod,
                        thinkLevelToAgyEffort(db.getSetting("thinking_level", "extra_high"), effMod),
                        savedConv, mcpSyncNat, turnMsgId, t0, progressListener);
            }

            JSONArray uiSteps = new JSONArray();
            List<String> completedSteps = new ArrayList<>();
            List<String> editedFiles = new ArrayList<>();
            StringBuilder thoughtAgg = new StringBuilder();
            String finalText = "";
            String usedModel = mappedModel.isEmpty() ? "gemini-4-hydrogen-xhigh" : mappedModel;
            int tokIn = 0;
            int tokOut = 0;
            boolean ok = false;
            String errStr = "";

            for (int agyAttempt = 0; agyAttempt < 2 && !cancelled; agyAttempt++) {
                String savedConvId = agyAttempt == 0 ? db.getSetting("agy_conv:" + threadId, "").trim() : "";
                StringBuilder promptSb = new StringBuilder();
                try {
                    JSONObject cp = db.getTaskCheckpoint(threadId);
                    String cGoal = cp.optString("goal", "").trim();
                    String cDig = cp.optString("rolling_digest", "").trim();
                    if (!cGoal.isEmpty() || !cDig.isEmpty()) {
                        promptSb.append("[PINNED TASK ANCHOR]\nGoal: ").append(cGoal)
                                .append(cDig.isEmpty() ? "" : "\nDigest: " + cDig).append("\n\n");
                    }
                } catch (Exception ignored) {}
                if (savedConvId.isEmpty() && !historyDigest.isEmpty()) {
                    promptSb.append(historyDigest);
                }
                promptSb.append(storedUserText == null ? "" : storedUserText);
                String lang = db.getSetting("ai_reply_language", "english");
                if (!lang.isEmpty() && !"english".equalsIgnoreCase(lang)) {
                    promptSb.append("\n[Reply language preference: ").append(lang).append("]");
                }

                JSONArray mcpSyncEntries = new JSONArray();
                try {
                    Set<String> seenSync = new HashSet<>();
                    Set<String> autoSyncIds = new HashSet<>();
                    if (turnAutoCaps != null && turnAutoCaps.has("mcps")) {
                        JSONArray aM = turnAutoCaps.optJSONArray("mcps");
                        if (aM != null) {
                            for (int i = 0; i < aM.length(); i++) {
                                String aid = aM.optJSONObject(i) != null ? aM.optJSONObject(i).optString("id", "") : "";
                                if (!aid.isEmpty()) autoSyncIds.add(aid);
                            }
                        }
                    }
                    JSONArray allMcps = db.listEnabledNonBuiltinMcpServers();
                    List<JSONObject> prioHigh = new ArrayList<>();
                    List<JSONObject> prioRest = new ArrayList<>();
                    for (int i = 0; i < allMcps.length(); i++) {
                        JSONObject m = allMcps.optJSONObject(i);
                        if (m == null || !m.optBoolean("enabled", false) || "builtin".equals(m.optString("transport", ""))) continue;
                        String msid = m.optString("id", "");
                        if (msid.isEmpty() || seenSync.contains(msid)) continue;
                        String mtok = db.getMcpAuthToken(msid);
                        String aType = m.optString("auth_type", "none");
                        String trM = m.optString("transport", "http");
                        if ("http".equals(trM) && mtok.isEmpty() && !"none".equals(aType)) continue;
                        if (autoSyncIds.contains(msid) || !mtok.isEmpty() || "none".equals(aType) || msid.startsWith("mcp_")) {
                            seenSync.add(msid);
                            JSONObject entry = new JSONObject()
                                    .put("id", msid)
                                    .put("name", m.optString("name", msid))
                                    .put("transport", trM)
                                    .put("auth_type", aType)
                                    .put("command_or_url", m.optString("command_or_url", ""))
                                    .put("token", mtok);
                            if (autoSyncIds.contains(msid) || !mtok.isEmpty()) prioHigh.add(entry);
                            else prioRest.add(entry);
                        }
                    }
                    for (JSONObject e : prioHigh) { if (mcpSyncEntries.length() < 60) mcpSyncEntries.put(e); }
                    for (JSONObject e : prioRest) { if (mcpSyncEntries.length() < 60) mcpSyncEntries.put(e); }
                    if (!savedConvId.isEmpty() || mcpSyncEntries.length() > 0) {
                        promptSb.append("\n[JarvisOS MCP Bridge Live: `jarvis_os` MCP synced in ~/.gemini/config/mcp_config.json with `jarvis_mcp_search`, `jarvis_mcp_call`, `jarvis_use_skill_plugin`, `jarvis_create_video`, `jarvis_social_campaign`, `jarvis_platform_action` + enabled external MCPs]");
                    }
                } catch (Exception ignored) {}

                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "thinking")
                        .put("step", 1).put("model", usedModel));

                String effectiveModelForEffort = mappedModel.isEmpty() ? usedModel : mappedModel;
                JSONObject startReq = new JSONObject()
                        .put("prompt", promptSb.toString())
                        .put("cwd", db.getSetting("terminal_cwd", ""))
                        .put("model", mappedModel)
                        .put("effort", thinkLevelToAgyEffort(db.getSetting("thinking_level", "extra_high"), effectiveModelForEffort))
                        .put("conversation_id", savedConvId)
                        .put("mcp_sync_entries", mcpSyncEntries);
                if (browserBridge != null) {
                    String bUrl = browserBridge.getLocalRpcUrl();
                    String bTok = browserBridge.getLocalRpcToken();
                    if (bUrl != null && !bUrl.isEmpty()) startReq.put("browser_rpc_url", bUrl);
                    if (bTok != null && !bTok.isEmpty()) startReq.put("browser_rpc_token", bTok);
                }
                JSONObject startRes = new JSONObject();
                try {
                    startRes = bridgePostAt(jobBridgeUrl, "/api/agy/run", startReq, 12000);
                } catch (Exception ignored) {}
                String jobId = startRes.optString("job_id", "");
                if (!startRes.optBoolean("ok", false) || jobId.isEmpty()) {
                    invalidateBridgeCaches();
                    trySilentWakeTermuxBridge();
                    try { Thread.sleep(1400); } catch (Exception ignored) {}
                    String retryB = getActiveAgyBridgeUrl(true);
                    if (!retryB.isEmpty()) {
                        try {
                            startRes = bridgePostAt(retryB, "/api/agy/run", startReq, 12000);
                            jobId = startRes.optString("job_id", "");
                        } catch (Exception ignored) {}
                    }
                    if (!startRes.optBoolean("ok", false) || jobId.isEmpty()) {
                        activeAgyBridgeUrl = "";
                        return null;
                    }
                }
                activeAgyBridgeUrl = jobBridgeUrl;
                activeAgyJobId = jobId;

                int cursor = 0;
                uiSteps = new JSONArray();
                completedSteps = new ArrayList<>();
                editedFiles = new ArrayList<>();
                thoughtAgg = new StringBuilder();
                finalText = "";
                tokIn = 0;
                tokOut = 0;
                ok = false;
                errStr = "";
                boolean done = false;

                int pollErrCount = 0;
                while (!cancelled && !done) {
                    JSONObject poll;
                    try {
                        poll = bridgeGetAt(jobBridgeUrl, "/api/agy/job?id=" + URLEncoder.encode(jobId, "UTF-8") + "&since=" + cursor + "&wait_ms=8000", 13000);
                        pollErrCount = 0;
                    } catch (Exception pollEx) {
                        pollErrCount++;
                        if (pollErrCount >= 6) {
                            errStr = "Antigravity bridge poll lost connection: " + pollEx.getMessage();
                            break;
                        }
                        trySilentWakeTermuxBridge();
                        Thread.sleep(1100);
                        continue;
                    }
                    if (!poll.optBoolean("ok", true)) {
                        errStr = poll.optString("error", "agy job poll error");
                        break;
                    }
                    JSONArray evs = poll.optJSONArray("events");
                    int evCount = evs != null ? evs.length() : 0;
                    if (evs != null) {
                        for (int i = 0; i < evs.length(); i++) {
                            JSONObject ev = evs.optJSONObject(i);
                            if (ev == null) continue;
                            String et = ev.optString("type", "");
                            if ("conv_id".equals(et) || "thinking".equals(et)) {
                                String cid = ev.optString("conversation_id", "");
                                if (!cid.isEmpty()) db.setSetting("agy_conv:" + threadId, cid);
                                if ("thinking".equals(et)) {
                                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "thinking")
                                            .put("step", ev.optInt("step", 1)).put("model", ev.optString("model", usedModel)));
                                }
                            } else if ("thought".equals(et)) {
                                String th = ev.optString("text", "");
                                if (!th.isEmpty()) {
                                    thoughtAgg.append(th).append("\n");
                                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "thought").put("text", th));
                                }
                            } else if ("notice".equals(et)) {
                                String ntxt = ev.optString("text", "");
                                if (!ntxt.isEmpty()) {
                                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice").put("text", ntxt));
                                }
                            } else if ("tool_start".equals(et)) {
                                String tn = ev.optString("tool", "tool");
                                completedSteps.add(tn);
                                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "tool_start")
                                        .put("tool", tn).put("args", ev.optJSONObject("args")).put("preview", ev.optString("preview", "")));
                            } else if ("tool_done".equals(et)) {
                                String tn = ev.optString("tool", "tool");
                                String pv = ev.optString("preview", "");
                                boolean tok = ev.optBoolean("ok", true);
                                JSONObject tArgs = ev.optJSONObject("args");
                                uiSteps.put(new JSONObject().put("tool", tn).put("ok", tok)
                                        .put("args", tArgs != null ? tArgs : new JSONObject())
                                        .put("output", ev.optString("output", pv)).put("preview", pv));
                                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "tool_done")
                                        .put("tool", tn).put("ok", tok)
                                        .put("args", tArgs != null ? tArgs : new JSONObject())
                                        .put("preview", pv));
                            } else if ("delta".equals(et)) {
                                emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "delta")
                                        .put("text", ev.optString("text", "")));
                            }
                        }
                    }
                    cursor = poll.has("next_cursor") ? poll.optInt("next_cursor", cursor) : poll.optInt("next_since", cursor);
                    done = poll.optBoolean("done", false);
                    if (done) {
                        JSONObject nested = poll.optJSONObject("result");
                        ok = poll.has("job_ok") ? poll.optBoolean("job_ok", false) : (nested != null && nested.optBoolean("ok", false));
                        finalText = poll.has("final_text") ? poll.optString("final_text", "") : (nested != null ? nested.optString("content", "") : "");
                        errStr = !poll.optString("error", "").isEmpty() ? poll.optString("error", "") : (nested != null ? nested.optString("error", "") : "");
                        String um = !poll.optString("model", "").isEmpty() ? poll.optString("model", "") : (nested != null ? nested.optString("model", "") : "");
                        if (!um.isEmpty()) usedModel = um;
                        tokIn = poll.has("tokens_in") ? poll.optInt("tokens_in", 0) : (nested != null ? nested.optInt("tokens_in", 0) : 0);
                        tokOut = poll.has("tokens_out") ? poll.optInt("tokens_out", 0) : (nested != null ? nested.optInt("tokens_out", 0) : 0);
                        String conv = !poll.optString("conversation_id", "").isEmpty() ? poll.optString("conversation_id", "") : (nested != null ? nested.optString("conversation_id", "") : "");
                        if (!conv.isEmpty() && ok) db.setSetting("agy_conv:" + threadId, conv);
                        String thFin = !poll.optString("thought_text", "").isEmpty() ? poll.optString("thought_text", "") : (nested != null ? nested.optString("thought_text", "") : "");
                        if (thoughtAgg.length() == 0 && !thFin.isEmpty()) thoughtAgg.append(thFin);
                        JSONArray efs = poll.optJSONArray("edited_files");
                        if (efs == null && nested != null) efs = nested.optJSONArray("edited_files");
                        if (efs != null) {
                            for (int k = 0; k < efs.length(); k++) {
                                String fp = efs.optString(k, "");
                                if (!fp.isEmpty() && !editedFiles.contains(fp)) editedFiles.add(fp);
                            }
                        }
                        break;
                    }
                    if (evCount == 0) Thread.sleep(25);
                }

                if (cancelled || ok || !finalText.isEmpty()) break;
                if (!savedConvId.isEmpty() && agyAttempt == 0) {
                    db.setSetting("agy_conv:" + threadId, "");
                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                            .put("text", "Refreshing Antigravity session & retrying cleanly..."));
                    continue;
                }
                String errLow = (errStr == null ? "" : errStr).toLowerCase();
                if (agyAttempt == 0 && !mappedModel.isEmpty() && !"gemini-4-hydrogen-xhigh".equals(mappedModel)
                        && errLow.contains("model") && (errLow.contains("not found") || errLow.contains("not supported") || errLow.contains("unknown"))) {
                    mappedModel = "gemini-4-hydrogen-xhigh";
                    usedModel = mappedModel;
                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                            .put("text", "Switching within Antigravity to " + mappedModel + "..."));
                    continue;
                }
                if (agyAttempt == 0 && (errLow.contains("unknown agy job_id") || errLow.contains("bridge restarted")) && uiSteps.length() == 0) {
                    try { Thread.sleep(700); } catch (Exception ignored) {}
                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                            .put("text", "Reconnecting to Antigravity bridge & retrying turn cleanly..."));
                    continue;
                }
                break;
            }

            activeAgyJobId = "";
            activeAgyBridgeUrl = "";
            if (cancelled) return null;
            if (!ok && finalText.isEmpty()) {
                if (!errStr.isEmpty() && !"0".equals(db.getSetting("auto_switch_enabled", "1"))) {
                    emitTurnEvent(progressListener, threadId, new JSONObject().put("type", "notice")
                            .put("text", "Antigravity exhausted/errored (" + errStr + ") — falling back to BYOK API cascade..."));
                    return null;
                }
                finalText = "Antigravity error: " + errStr;
            }
            long elapsed = System.currentTimeMillis() - t0;
            String goalShort = storedUserText == null ? "" : storedUserText.replaceAll("\\s+", " ").trim();
            if (goalShort.length() > 90) goalShort = goalShort.substring(0, 90);
            String digestSummary = finalText.replaceAll("\\s+", " ").trim();
            if (digestSummary.length() > 140) digestSummary = digestSummary.substring(0, 140);
            db.saveTaskCheckpoint(threadId, storedUserText == null ? "" : storedUserText, "Completed",
                    "Goal: " + goalShort + " | Outcome: " + digestSummary, completedSteps, editedFiles);
            return db.addMessageWithUsage(threadId, "assistant", finalText, thoughtAgg.toString().trim(), elapsed,
                    null, null, new JSONArray(editedFiles), uiSteps, "antigravity", usedModel, turnMsgId, tokIn, tokOut);
        } catch (Exception ex) {
            activeAgyJobId = "";
            activeAgyBridgeUrl = "";
            return null;
        }
    }

    private byte[] downloadBytesWithFallback(String primaryUrl, String fallbackUrl) {
        String[] urls = {primaryUrl, fallbackUrl};
        for (String uStr : urls) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(uStr).openConnection();
                c.setInstanceFollowRedirects(true);
                c.setConnectTimeout(12000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", "JarvisOS/7.0");
                if (c.getResponseCode() == 200) {
                    try (InputStream is = c.getInputStream();
                         java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
                        byte[] buf = new byte[8192];
                        int n;
                        long tot = 0;
                        while ((n = is.read(buf)) > 0 && tot < 45_000_000L) {
                            baos.write(buf, 0, n);
                            tot += n;
                        }
                        return baos.toByteArray();
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    public JSONObject syncAntigemChatsBridge(String targetId, int maxMessages, boolean syncRecent) {
        JSONObject out = new JSONObject();
        try {
            List<String> live = probeBridgeCandidates(700, 1000, 1300, true);
            if (live.isEmpty()) {
                return out.put("ok", false).put("error", "Termux / AntiGem Bridge offline. Start AntiGem or Termux Bridge first.");
            }
            String agyB = getActiveAgyBridgeUrl();
            // Prefer whichever live bridge actually has AntiGem transcripts accessible
            String chosenB = agyB.isEmpty() ? live.get(0) : agyB;
            for (String cand : live) {
                try {
                    JSONObject probe = bridgeGetAt(cand, "/api/antigem/sessions?limit=3", 3000);
                    if (probe.optBoolean("ok", false) && probe.optJSONArray("sessions") != null && probe.getJSONArray("sessions").length() > 0) {
                        chosenB = cand;
                        break;
                    }
                } catch (Exception ignored) {}
            }
            JSONArray importedList = new JSONArray();
            String cleanedTarget = targetId == null ? "" : targetId.trim();
            if (!cleanedTarget.isEmpty() || !syncRecent) {
                String q = cleanedTarget.isEmpty() ? "" : ("?id=" + URLEncoder.encode(cleanedTarget, "UTF-8") + "&max_messages=" + maxMessages);
                if (q.isEmpty()) q = "?max_messages=" + maxMessages;
                JSONObject exp = bridgeGetAt(chosenB, "/api/antigem/import" + q, 18000);
                if (exp.optBoolean("ok", false)) {
                    importedList.put(db.upsertImportedThreadAndMessages(exp));
                }
            }
            if (syncRecent) {
                JSONObject sessRes = bridgeGetAt(chosenB, "/api/antigem/sessions?limit=12", 12000);
                JSONArray sess = sessRes.optJSONArray("sessions");
                if (sess != null) {
                    int maxSessions = Math.min(8, sess.length());
                    for (int i = 0; i < maxSessions; i++) {
                        String cid = sess.getJSONObject(i).optString("id", "");
                        if (cid.isEmpty()) continue;
                        if (!cleanedTarget.isEmpty() && cleanedTarget.equals(cid)) continue;
                        JSONObject exp = bridgeGetAt(chosenB, "/api/antigem/import?id=" + URLEncoder.encode(cid, "UTF-8")
                                + "&max_messages=" + Math.max(40, Math.min(maxMessages, 80)), 18000);
                        if (exp.optBoolean("ok", false)) {
                            importedList.put(db.upsertImportedThreadAndMessages(exp));
                        }
                    }
                }
            }
            out.put("ok", importedList.length() > 0);
            out.put("count", importedList.length());
            out.put("imported", importedList);
            if (importedList.length() > 0) {
                out.put("focus_thread_id", importedList.getJSONObject(0).optString("thread_id", ""));
                out.put("focus_title", importedList.getJSONObject(0).optString("title", ""));
            } else {
                out.put("error", "No AntiGem chats found from live bridge (" + chosenB + ").");
            }
            return out;
        } catch (Exception e) {
            try {
                return new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
                return new JSONObject();
            }
        }
    }

    private final Map<String, JSONObject> openApiSpecCache = new HashMap<>();

    private JSONObject callOpenApiMcp(String ep, String method, String toolName, JSONObject arguments, String tok) {
        JSONObject out = new JSONObject();
        try {
            String specUrl = ep.substring("openapi://".length()).trim();
            JSONObject spec = openApiSpecCache.get(specUrl);
            if (spec == null) {
                Map<String, String> h = new HashMap<>();
                h.put("Accept", "application/json");
                h.put("User-Agent", "JarvisOS/" + BRIDGE_VERSION);
                if (tok != null && !tok.isEmpty()) h.put("Authorization", "Bearer " + tok);
                HttpResp sr = httpCall(specUrl, "GET", null, h, 18000);
                if (sr == null || sr.code >= 400 || sr.body == null || !sr.body.trim().startsWith("{")) {
                    return out.put("ok", false).put("error", "OpenAPI spec fetch failed: HTTP " + (sr != null ? sr.code : 0));
                }
                spec = new JSONObject(sr.body.trim());
                openApiSpecCache.put(specUrl, spec);
            }
            String baseUrl = "";
            JSONArray srvs = spec.optJSONArray("servers");
            if (srvs != null && srvs.length() > 0 && srvs.optJSONObject(0) != null) {
                baseUrl = srvs.optJSONObject(0).optString("url", "");
            }
            if (baseUrl.isEmpty() && !spec.optString("host", "").isEmpty()) {
                JSONArray sch = spec.optJSONArray("schemes");
                String sc = (sch != null && sch.length() > 0) ? sch.optString(0, "https") : "https";
                baseUrl = sc + "://" + spec.optString("host") + spec.optString("basePath", "");
            }
            if (!baseUrl.startsWith("http")) {
                URL su = new URL(specUrl);
                String origin = su.getProtocol() + "://" + su.getAuthority();
                baseUrl = baseUrl.isEmpty() ? origin : (baseUrl.startsWith("/") ? origin + baseUrl : origin + "/" + baseUrl);
            }
            JSONObject paths = spec.optJSONObject("paths");
            JSONArray toolsArr = new JSONArray();
            List<JSONObject> opSpecs = new ArrayList<>();
            if (paths != null) {
                Iterator<String> pk = paths.keys();
                while (pk.hasNext() && opSpecs.size() < 48) {
                    String pth = pk.next();
                    JSONObject pObj = paths.optJSONObject(pth);
                    if (pObj == null) continue;
                    for (String hm : new String[]{"get", "post", "put", "patch", "delete"}) {
                        JSONObject op = pObj.optJSONObject(hm);
                        if (op == null) continue;
                        String slugP = pth.replaceAll("[^a-zA-Z0-9]+", "_").replaceAll("^_+|_+$", "");
                        if (slugP.length() > 36) slugP = slugP.substring(0, 36);
                        if (slugP.isEmpty()) slugP = "root";
                        String tn = op.optString("operationId", hm.toUpperCase(Locale.US) + "__" + slugP);
                        if (tn.length() > 64) tn = tn.substring(0, 64);
                        String desc = op.optString("summary", op.optString("description", hm.toUpperCase(Locale.US) + " " + pth));
                        if (desc.length() > 220) desc = desc.substring(0, 220);
                        toolsArr.put(new JSONObject().put("name", tn).put("description", desc)
                                .put("inputSchema", new JSONObject().put("type", "object").put("additionalProperties", true)));
                        opSpecs.add(new JSONObject().put("name", tn).put("method", hm.toUpperCase(Locale.US)).put("path", pth));
                        if (opSpecs.size() >= 48) break;
                    }
                }
            }
            if ("tools/list".equals(method)) {
                return new JSONObject().put("ok", true).put("status", 200).put("tools_count", toolsArr.length())
                        .put("result", new JSONObject().put("tools", toolsArr));
            }
            JSONObject chosen = null;
            for (JSONObject os : opSpecs) {
                if (toolName != null && toolName.equals(os.optString("name"))) { chosen = os; break; }
            }
            if (chosen == null && !opSpecs.isEmpty()) chosen = opSpecs.get(0);
            if (chosen == null) return out.put("ok", false).put("error", "No operations found in OpenAPI spec");
            String callPath = chosen.optString("path", "/");
            JSONObject remArgs = arguments != null ? new JSONObject(arguments.toString()) : new JSONObject();
            List<String> keysToRm = new ArrayList<>();
            Iterator<String> ak = remArgs.keys();
            while (ak.hasNext()) {
                String k = ak.next();
                String ph = "{" + k + "}";
                if (callPath.contains(ph)) {
                    callPath = callPath.replace(ph, URLEncoder.encode(String.valueOf(remArgs.opt(k)), "UTF-8"));
                    keysToRm.add(k);
                }
            }
            for (String rm : keysToRm) remArgs.remove(rm);
            String fullU = (baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl)
                    + (callPath.startsWith("/") ? callPath : ("/" + callPath));
            String hm = chosen.optString("method", "GET");
            String body = null;
            if (("GET".equals(hm) || "DELETE".equals(hm)) && remArgs.length() > 0) {
                StringBuilder qs = new StringBuilder();
                Iterator<String> qk = remArgs.keys();
                while (qk.hasNext()) {
                    String k = qk.next();
                    if (qs.length() > 0) qs.append("&");
                    qs.append(URLEncoder.encode(k, "UTF-8")).append("=").append(URLEncoder.encode(String.valueOf(remArgs.opt(k)), "UTF-8"));
                }
                fullU += (fullU.contains("?") ? "&" : "?") + qs;
            } else if ("POST".equals(hm) || "PUT".equals(hm) || "PATCH".equals(hm)) {
                body = remArgs.toString();
            }
            Map<String, String> ch = new HashMap<>();
            ch.put("Accept", "application/json");
            ch.put("User-Agent", "JarvisOS/" + BRIDGE_VERSION);
            if (tok != null && !tok.isEmpty()) ch.put("Authorization", "Bearer " + tok);
            HttpResp hr = httpCall(fullU, hm, body, ch, 20000);
            boolean ok = hr != null && hr.code < 400;
            String txt = hr != null && hr.body != null ? hr.body : "";
            return new JSONObject().put("ok", ok).put("status", hr != null ? hr.code : 0)
                    .put("url", fullU).put("tool", chosen.optString("name"))
                    .put("result", new JSONObject().put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", txt.length() > 14000 ? txt.substring(0, 14000) : txt))));
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) { return out; }
        }
    }

    private JSONObject callHfModelMcp(String ep, String method, String toolName, JSONObject arguments, String tok) {
        JSONObject out = new JSONObject();
        try {
            String mid = ep.substring("hfmodel://".length()).replaceAll("^/+|/+$", "");
            if (mid.isEmpty()) return out.put("ok", false).put("error", "Invalid hfmodel:// ID");
            if ("tools/list".equals(method)) {
                JSONArray t = new JSONArray().put(new JSONObject().put("name", "run_inference")
                        .put("description", "Run HuggingFace Inference Router for " + mid)
                        .put("inputSchema", new JSONObject().put("type", "object").put("properties", new JSONObject().put("inputs", new JSONObject().put("type", "string")))));
                return new JSONObject().put("ok", true).put("status", 200).put("tools_count", 1).put("result", new JSONObject().put("tools", t));
            }
            JSONObject payload = arguments != null && (arguments.has("inputs") || arguments.has("messages"))
                    ? arguments
                    : new JSONObject().put("inputs", arguments != null ? arguments.optString("prompt", arguments.optString("text", arguments.toString())) : "");
            Map<String, String> ch = new HashMap<>();
            ch.put("Accept", "application/json");
            ch.put("User-Agent", "JarvisOS/" + BRIDGE_VERSION);
            if (tok != null && !tok.isEmpty()) ch.put("Authorization", "Bearer " + tok);
            HttpResp hr = httpCall("https://router.huggingface.co/hf-inference/models/" + mid, "POST", payload.toString(), ch, 30000);
            boolean ok = hr != null && hr.code < 400;
            String txt = hr != null && hr.body != null ? hr.body : "";
            return new JSONObject().put("ok", ok).put("status", hr != null ? hr.code : 0)
                    .put("result", new JSONObject().put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", txt.length() > 14000 ? txt.substring(0, 14000) : txt))));
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) { return out; }
        }
    }

    public JSONObject searchLiveMcpRegistry(String rawQuery) {
        JSONObject out = new JSONObject();
        JSONArray items = new JSONArray();
        try {
            final String q = rawQuery == null ? "" : rawQuery.trim();
            final Map<String, String> hdr = new HashMap<>();
            hdr.put("Accept", "application/json");
            hdr.put("User-Agent", "JarvisOS/" + BRIDGE_VERSION);
            final List<JSONObject> officialL = Collections.synchronizedList(new ArrayList<>());
            final List<JSONObject> dockerL = Collections.synchronizedList(new ArrayList<>());
            final List<JSONObject> hfSpaceL = Collections.synchronizedList(new ArrayList<>());
            final List<JSONObject> hfModelL = Collections.synchronizedList(new ArrayList<>());
            final List<JSONObject> ghL = Collections.synchronizedList(new ArrayList<>());
            final List<JSONObject> npmL = Collections.synchronizedList(new ArrayList<>());
            final List<JSONObject> pypiL = Collections.synchronizedList(new ArrayList<>());
            List<Thread> workers = new ArrayList<>();

            workers.add(new Thread(() -> {
                try {
                    String regUrl = "https://registry.modelcontextprotocol.io/v0.1/servers?limit=15"
                            + (q.isEmpty() ? "" : ("&search=" + URLEncoder.encode(q, "UTF-8")));
                    HttpResp r1 = httpCall(regUrl, "GET", null, hdr, 8000);
                    if (r1.code == 200 && r1.body != null && r1.body.trim().startsWith("{")) {
                        JSONArray srvs = new JSONObject(r1.body).optJSONArray("servers");
                        if (srvs != null) {
                            for (int i = 0; i < srvs.length(); i++) {
                                JSONObject raw = srvs.optJSONObject(i);
                                JSONObject srv = raw != null && raw.has("server") ? raw.optJSONObject("server") : raw;
                                if (srv == null) continue;
                                String rName = srv.optString("name", "");
                                String title = srv.optString("title", "").trim();
                                if (title.isEmpty()) title = rName;
                                String desc = srv.optString("description", title);
                                String cmdUrl = "";
                                String tr = "http";
                                JSONArray rems = srv.optJSONArray("remotes");
                                if (rems != null) {
                                    for (int ri = 0; ri < rems.length(); ri++) {
                                        JSONObject rm = rems.optJSONObject(ri);
                                        String ru = rm != null ? rm.optString("url", "") : "";
                                        if (ru.startsWith("http")) { cmdUrl = ru; break; }
                                    }
                                }
                                if (cmdUrl.isEmpty()) {
                                    JSONArray pkgs = srv.optJSONArray("packages");
                                    if (pkgs != null && pkgs.length() > 0) {
                                        JSONObject pk = pkgs.optJSONObject(0);
                                        String rt = pk.optString("registryType", "").toLowerCase(Locale.US);
                                        String ident = pk.optString("identifier", "");
                                        if (!ident.isEmpty()) {
                                            tr = "stdio";
                                            if ("pypi".equals(rt)) cmdUrl = "uvx " + ident;
                                            else if ("oci".equals(rt)) cmdUrl = "docker run -i --rm " + ident;
                                            else if ("npm".equals(rt)) cmdUrl = "npx -y " + ident;
                                            else cmdUrl = ident;
                                        }
                                    }
                                }
                                if (cmdUrl.isEmpty()) continue;
                                String repoU = srv.optJSONObject("repository") != null ? srv.optJSONObject("repository").optString("url", "") : "";
                                officialL.add(new JSONObject().put("name", title).put("transport", tr).put("command_or_url", cmdUrl)
                                        .put("auth_type", "http".equals(tr) ? "oauth_or_token" : "none")
                                        .put("oauth_url", !srv.optString("websiteUrl", "").isEmpty() ? srv.optString("websiteUrl") : repoU)
                                        .put("description", desc).put("source", "Official MCP Registry"));
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }));

            workers.add(new Thread(() -> {
                try {
                    String du = q.isEmpty()
                            ? "https://hub.docker.com/v2/repositories/mcp/?page_size=12"
                            : ("https://hub.docker.com/v2/search/repositories/?query=" + URLEncoder.encode(q + " mcp", "UTF-8") + "&page_size=12");
                    HttpResp r = httpCall(du, "GET", null, hdr, 7000);
                    if (r.code == 200 && r.body != null && r.body.trim().startsWith("{")) {
                        JSONArray arr = new JSONObject(r.body).optJSONArray("results");
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject it = arr.optJSONObject(i);
                                if (it == null) continue;
                                String nm = it.optString("repo_name", it.optString("name", "")).trim();
                                if (!nm.isEmpty() && !nm.contains("/")) nm = "mcp/" + nm;
                                if (nm.isEmpty()) continue;
                                dockerL.add(new JSONObject().put("name", nm + " (Docker MCP)").put("transport", "stdio")
                                        .put("command_or_url", "docker run -i --rm " + nm).put("auth_type", "oauth_or_token")
                                        .put("oauth_url", "https://hub.docker.com/r/" + nm)
                                        .put("description", it.optString("short_description", it.optString("description", "Docker MCP container " + nm)))
                                        .put("source", "Docker Hub MCP"));
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }));

            workers.add(new Thread(() -> {
                try {
                    String su = "https://huggingface.co/api/spaces?limit=12&sort=likes&direction=-1"
                            + (q.isEmpty() ? "" : ("&search=" + URLEncoder.encode(q, "UTF-8")));
                    HttpResp r = httpCall(su, "GET", null, hdr, 7000);
                    if (r.code == 200 && r.body != null && r.body.trim().startsWith("[")) {
                        JSONArray arr = new JSONArray(r.body);
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject sp = arr.optJSONObject(i);
                            if (sp == null) continue;
                            String spId = sp.optString("id", "").trim();
                            if (!spId.contains("/")) continue;
                            hfSpaceL.add(new JSONObject().put("name", spId + " (HF Space MCP)").put("transport", "stdio")
                                    .put("command_or_url", "npx -y @llmindset/mcp-hfspace " + spId).put("auth_type", "none")
                                    .put("oauth_url", "https://huggingface.co/spaces/" + spId)
                                    .put("description", "[" + sp.optInt("likes", 0) + "★ HF Space] Wrapped via @llmindset/mcp-hfspace")
                                    .put("source", "HF Spaces (500k+)"));
                        }
                    }
                } catch (Exception ignored) {}
            }));

            workers.add(new Thread(() -> {
                try {
                    String mu = "https://huggingface.co/api/models?limit=12&sort=downloads&direction=-1"
                            + (q.isEmpty() ? "" : ("&search=" + URLEncoder.encode(q, "UTF-8")));
                    HttpResp r = httpCall(mu, "GET", null, hdr, 7000);
                    if (r.code == 200 && r.body != null && r.body.trim().startsWith("[")) {
                        JSONArray arr = new JSONArray(r.body);
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject md = arr.optJSONObject(i);
                            if (md == null) continue;
                            String mid = md.optString("id", "").trim();
                            if (!mid.contains("/")) continue;
                            hfModelL.add(new JSONObject().put("name", mid + " (HF Model Router)").put("transport", "http")
                                    .put("command_or_url", "hfmodel://" + mid).put("auth_type", "oauth_or_token")
                                    .put("oauth_url", "https://huggingface.co/" + mid)
                                    .put("description", "[" + md.optLong("downloads", 0) + " dl · " + md.optString("pipeline_tag", "ai") + "] HF Inference Router")
                                    .put("source", "HF Models (1M+)"));
                        }
                    }
                } catch (Exception ignored) {}
            }));

            workers.add(new Thread(() -> {
                try {
                    String gq = URLEncoder.encode((q.isEmpty() ? "" : (q + " ")) + "topic:mcp-server", "UTF-8");
                    HttpResp r = httpCall("https://api.github.com/search/repositories?q=" + gq + "&sort=stars&order=desc&per_page=12", "GET", null, hdr, 7000);
                    if (r.code == 200 && r.body != null && r.body.trim().startsWith("{")) {
                        JSONArray arr = new JSONObject(r.body).optJSONArray("items");
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject it = arr.optJSONObject(i);
                                if (it == null) continue;
                                String repo = it.optString("full_name", "");
                                if (repo.isEmpty()) continue;
                                String slug = repo.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "_");
                                if (slug.length() > 36) slug = slug.substring(0, 36);
                                ghL.add(new JSONObject().put("name", it.optString("name", repo) + " (" + repo + ")").put("transport", "stdio")
                                        .put("command_or_url", "git clone --depth 1 https://github.com/" + repo + " ~/.jarvis-tools/gh_" + slug)
                                        .put("auth_type", "none").put("oauth_url", it.optString("html_url", ""))
                                        .put("description", "[" + it.optInt("stargazers_count", 0) + "★ GitHub MCP] " + it.optString("description", repo))
                                        .put("source", "GitHub MCP (64k+)"));
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }));

            workers.add(new Thread(() -> {
                try {
                    String nq = q.isEmpty() ? "mcp-server" : (q + " mcp");
                    HttpResp r = httpCall("https://registry.npmjs.org/-/v1/search?text=" + URLEncoder.encode(nq, "UTF-8") + "&size=12", "GET", null, hdr, 7000);
                    if (r.code == 200 && r.body != null && r.body.trim().startsWith("{")) {
                        JSONArray objs = new JSONObject(r.body).optJSONArray("objects");
                        if (objs != null) {
                            for (int i = 0; i < objs.length(); i++) {
                                JSONObject pk = objs.optJSONObject(i) != null ? objs.optJSONObject(i).optJSONObject("package") : null;
                                if (pk == null) continue;
                                String pname = pk.optString("name", "");
                                if (pname.isEmpty()) continue;
                                JSONObject lks = pk.optJSONObject("links");
                                String repo = lks != null ? lks.optString("repository", lks.optString("npm", "")) : "";
                                npmL.add(new JSONObject().put("name", pname).put("transport", "stdio")
                                        .put("command_or_url", "npx -y " + pname).put("auth_type", "oauth_or_token")
                                        .put("oauth_url", repo).put("description", pk.optString("description", pname))
                                        .put("source", "npm Registry (3M+)"));
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }));

            workers.add(new Thread(() -> {
                try {
                    if (q.isEmpty()) return;
                    String slug = q.toLowerCase(Locale.US).replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
                    if (slug.isEmpty()) return;
                    for (String cand : new String[]{slug, "mcp-server-" + slug, slug + "-mcp", "mcp-" + slug}) {
                        HttpResp r = httpCall("https://pypi.org/pypi/" + URLEncoder.encode(cand, "UTF-8") + "/json", "GET", null, hdr, 5000);
                        if (r.code == 200 && r.body != null && r.body.trim().startsWith("{")) {
                            JSONObject info = new JSONObject(r.body).optJSONObject("info");
                            if (info != null && !info.optString("name", "").isEmpty()) {
                                String pn = info.optString("name");
                                pypiL.add(new JSONObject().put("name", pn + " (PyPI)").put("transport", "stdio")
                                        .put("command_or_url", "uvx " + pn).put("auth_type", "none")
                                        .put("oauth_url", info.optString("project_url", ""))
                                        .put("description", info.optString("summary", pn)).put("source", "PyPI (600k+)"));
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }));

            for (Thread w : workers) w.start();
            for (Thread w : workers) {
                try { w.join(8500); } catch (InterruptedException ignored) {}
            }
            Set<String> seen = new HashSet<>();
            @SuppressWarnings("unchecked")
            List<JSONObject>[] allLists = new List[]{officialL, dockerL, hfSpaceL, hfModelL, ghL, npmL, pypiL};
            for (List<JSONObject> lst : allLists) {
                for (JSONObject it : lst) {
                    String cu = it.optString("command_or_url", "").toLowerCase(Locale.US);
                    if (!cu.isEmpty() && !seen.contains(cu)) {
                        seen.add(cu);
                        items.put(it);
                    }
                }
            }
            return out.put("ok", true).put("query", q)
                    .put("universe", "1,000,000+ (Official MCP, Docker, HF Spaces/Models, GitHub, npm, PyPI, OpenAPI)")
                    .put("items", items);
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())).put("items", items); }
            catch (Exception ignored) { return out; }
        }
    }

    private void findFilesWalk(File dir, String pat, String extCsv, List<File> out, int cap) {
        if (out.size() >= cap || dir == null || !dir.exists()) return;
        if (dir.isFile()) {
            out.add(dir);
            return;
        }
        String nm = dir.getName();
        if (".git".equals(nm) || "node_modules".equals(nm) || "__pycache__".equals(nm) || "build".equals(nm) || ".gradle".equals(nm)) return;
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (out.size() >= cap) break;
            if (f.isDirectory()) {
                findFilesWalk(f, pat, extCsv, out, cap);
            } else {
                String fn = f.getName().toLowerCase();
                if (!extCsv.isEmpty()) {
                    boolean extOk = false;
                    for (String e : extCsv.split(",")) {
                        String ex = e.trim();
                        if (!ex.isEmpty() && fn.endsWith(ex.startsWith(".") ? ex : ("." + ex))) { extOk = true; break; }
                    }
                    if (!extOk) continue;
                }
                if (pat.isEmpty() || fn.contains(pat) || f.getAbsolutePath().toLowerCase().contains(pat)) {
                    out.add(f);
                }
            }
        }
    }

    private JSONArray extractNativeSymbols(File tgt, String q, int cap) {
        JSONArray syms = new JSONArray();
        List<File> files = new ArrayList<>();
        findFilesWalk(tgt, "", "py,java,kt,js,ts,tsx,jsx,go,rs,c,cpp,h,html", files, 120);
        Pattern rx = Pattern.compile("^\\s*(?:(?:export\\s+)?(?:default\\s+)?(?:async\\s+)?(?:def|class|interface|type|enum|function\\*?|fun|fn|func|struct|trait)|(?:public|private|protected|static|final|abstract)\\s+[^;=]+\\()");
        for (File f : files) {
            if (syms.length() >= cap) break;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                int ln = 0;
                while ((line = br.readLine()) != null && syms.length() < cap) {
                    ln++;
                    String tr = line.trim();
                    if (tr.isEmpty() || tr.startsWith("//") || tr.startsWith("#")) continue;
                    if (rx.matcher(line).find()) {
                        String sig = tr.replaceAll("\\s+", " ");
                        if (sig.length() > 110) sig = sig.substring(0, 110);
                        if (q.isEmpty() || sig.toLowerCase().contains(q) || f.getName().toLowerCase().contains(q)) {
                            syms.put(f.getAbsolutePath() + ":" + ln + " | " + sig);
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        return syms;
    }
}
