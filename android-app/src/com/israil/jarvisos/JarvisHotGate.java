package com.israil.jarvisos;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Open "No-Rebuild" Hot-Extensible Gate + Zero-Termux Native agy Installer.
 * Lets users and Jarvis agents extend UI extensions, runtime custom HTTP/Shell tools,
 * live system prompt rules, and interactive mini-apps safely without rebuilding the APK.
 */
public final class JarvisHotGate {
    public static final String AGY_ANDROID_MANIFEST_URL =
            "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json";

    private static final Pattern VALID_TOOL_NAME = Pattern.compile("^[a-z][a-z0-9_]{1,48}$");
    private static final Pattern VALID_SLUG = Pattern.compile("^[a-z0-9_-]{1,48}$");
    private static final Pattern PLACEHOLDER_PAT = Pattern.compile("\\{\\{([A-Za-z0-9_.-]+)\\}\\}");

    public interface ProgressCallback {
        void onProgress(int pct, String message);
    }

    public interface UiHostCallback {
        void reloadUi(boolean forceFactory);
        void openMiniApp(String slug, String url);
    }

    private static volatile UiHostCallback uiHostCallback;

    private JarvisHotGate() {}

    public static void setUiHostCallback(UiHostCallback cb) {
        uiHostCallback = cb;
    }

    public static File liveUiDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "live_ui");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File liveExtensionsDir(Context ctx) {
        File d = new File(liveUiDir(ctx), "extensions");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File liveToolsDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "live_tools");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File miniAppsDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "mini_apps");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File nativeLocalBinDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "home/.local/bin");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File nativeAgyBinary(Context ctx) {
        return new File(nativeLocalBinDir(ctx), "agy");
    }

    public static boolean isNativeAgyInstalled(Context ctx) {
        File f = nativeAgyBinary(ctx);
        return f.isFile() && f.canExecute();
    }

    public static String resolveInitialUiUrl(Context ctx, JarvisDbHelper db) {
        try {
            if (db != null && "1".equals(db.getSetting("hot_ui_enabled", "0"))) {
                File f = new File(liveUiDir(ctx), "index.html");
                if (f.isFile() && f.length() > 4096) {
                    String head = readHeadUtf8(f, 8192);
                    if (head.contains("<html") || head.contains("<!doctype") || head.contains("<!DOCTYPE")) {
                        return "file://" + f.getAbsolutePath();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "file:///android_asset/ui/index.html";
    }

    public static void injectExtensionsIntoWebView(Context ctx, JarvisDbHelper db, WebView wv, String currentUrl) {
        if (ctx == null || wv == null) return;
        if (currentUrl != null && currentUrl.contains("safe=1")) return;
        if (db != null && "0".equals(db.getSetting("hot_extensions_enabled", "1"))) return;
        try {
            File cssFile = new File(liveUiDir(ctx), "overrides.css");
            if (cssFile.isFile() && cssFile.length() > 0 && cssFile.length() < 256_000) {
                String css = readTextFile(cssFile);
                String jsCss = "(function(){try{var e=document.getElementById('jarvis-hot-css');if(!e){e=document.createElement('style');e.id='jarvis-hot-css';document.head.appendChild(e);}e.textContent="
                        + JSONObject.quote(css) + ";}catch(err){console.error('HotCSS:',err);}})();";
                wv.evaluateJavascript(jsCss, null);
            }
            File extDir = liveExtensionsDir(ctx);
            File[] files = extDir.listFiles();
            if (files != null && files.length > 0) {
                Arrays.sort(files, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
                for (File f : files) {
                    if (!f.isFile() || !f.getName().endsWith(".js") || f.length() <= 0 || f.length() > 512_000) continue;
                    String code = readTextFile(f);
                    String wrapped = "(function(){try{\n" + code + "\n}catch(err){console.error("
                            + JSONObject.quote("HotExt[" + f.getName() + "]:") + ",err);}})();";
                    wv.evaluateJavascript(wrapped, null);
                }
            }
        } catch (Throwable ignored) {}
    }

    public static JSONObject seedLiveUiFromAsset(Context ctx, JarvisDbHelper db) {
        JSONObject out = new JSONObject();
        try {
            byte[] assetBytes;
            try (InputStream is = ctx.getAssets().open("ui/index.html")) {
                assetBytes = readAllBytes(is);
            }
            File dst = new File(liveUiDir(ctx), "index.html");
            try (FileOutputStream fos = new FileOutputStream(dst)) {
                fos.write(assetBytes);
            }
            if (db != null) db.setSetting("hot_ui_enabled", "1");
            return out.put("ok", true).put("path", dst.getAbsolutePath()).put("bytes", assetBytes.length);
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    public static JSONObject resetLiveUiToFactory(Context ctx, JarvisDbHelper db) {
        JSONObject out = new JSONObject();
        try {
            if (db != null) {
                db.setSetting("hot_ui_enabled", "0");
                db.setSetting("hot_extensions_enabled", "0");
            }
            UiHostCallback host = uiHostCallback;
            if (host != null) {
                new Handler(Looper.getMainLooper()).post(() -> host.reloadUi(true));
            }
            return out.put("ok", true).put("message", "Reset to Factory UI cleanly (safe mode).");
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    public static List<JSONObject> loadDynamicToolSchemas(Context ctx) {
        List<JSONObject> list = new ArrayList<>();
        try {
            JSONArray tools = readToolsArray(ctx);
            for (int i = 0; i < tools.length(); i++) {
                JSONObject t = tools.optJSONObject(i);
                if (t == null) continue;
                String name = t.optString("name", "").trim();
                if (!VALID_TOOL_NAME.matcher(name).matches()) continue;
                JSONObject params = t.optJSONObject("parameters");
                if (params == null) {
                    params = new JSONObject().put("type", "object").put("properties", new JSONObject());
                }
                list.add(new JSONObject()
                        .put("name", name)
                        .put("description", t.optString("description", "Custom runtime tool"))
                        .put("parameters", params));
            }
        } catch (Throwable ignored) {}
        return list;
    }

    public static JSONObject findDynamicTool(Context ctx, String name) {
        if (name == null || name.trim().isEmpty()) return null;
        JSONArray tools = readToolsArray(ctx);
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t != null && name.equals(t.optString("name", ""))) return t;
        }
        return null;
    }

    public static String executeDynamicTool(Context ctx, AgentNativeEngine engine, String name, JSONObject args) {
        try {
            JSONObject def = findDynamicTool(ctx, name);
            if (def == null) return null;
            String kind = def.optString("type", "http").trim().toLowerCase(Locale.US);
            JSONObject safeArgs = args != null ? args : new JSONObject();

            if ("shell".equals(kind)) {
                String tpl = def.optString("command_template", def.optString("command", ""));
                if (tpl.isEmpty()) return "{\"ok\":false,\"error\":\"Empty shell command_template\"}";
                String cmd = substituteTemplate(tpl, safeArgs, true);
                String cwd = safeArgs.optString("cwd", def.optString("cwd", ""));
                return engine.executeShellCommand(cmd, cwd, 90, false, "");
            }

            if ("http".equals(kind)) {
                String urlTpl = def.optString("url", "");
                if (urlTpl.isEmpty()) return "{\"ok\":false,\"error\":\"Empty http url\"}";
                String url = substituteTemplate(urlTpl, safeArgs, false);
                String method = def.optString("method", "GET").toUpperCase(Locale.US);
                Map<String, String> hdrs = new HashMap<>();
                JSONObject hDef = def.optJSONObject("headers");
                if (hDef != null) {
                    Iterator<String> it = hDef.keys();
                    while (it.hasNext()) {
                        String hk = it.next();
                        hdrs.put(hk, substituteTemplate(hDef.optString(hk, ""), safeArgs, false));
                    }
                }
                String body = null;
                if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) {
                    String bTpl = def.optString("body_template", "");
                    body = bTpl.isEmpty() ? safeArgs.toString() : substituteTemplate(bTpl, safeArgs, false);
                    if (!hdrs.containsKey("Content-Type")) hdrs.put("Content-Type", "application/json");
                }
                AgentNativeEngine.HttpResp hr = engine.httpCall(url, method, body, hdrs, 25000);
                return new JSONObject()
                        .put("ok", hr.code >= 200 && hr.code < 400)
                        .put("status", hr.code)
                        .put("body", hr.body != null && hr.body.length() > 12000 ? hr.body.substring(0, 12000) : (hr.body == null ? "" : hr.body))
                        .toString();
            }
            return new JSONObject().put("ok", false).put("error", "Unsupported custom tool type: " + kind).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    public static String loadCustomRulesText(Context ctx, JarvisDbHelper db) {
        StringBuilder sb = new StringBuilder();
        try {
            if (db != null) {
                String r = db.getSetting("custom_system_rules", "").trim();
                if (!r.isEmpty()) sb.append(r).append("\n");
            }
            File f = new File(liveToolsDir(ctx), "system_rules.txt");
            if (f.isFile() && f.length() > 0 && f.length() < 64_000) {
                String ft = readTextFile(f).trim();
                if (!ft.isEmpty()) sb.append(ft);
            }
        } catch (Throwable ignored) {}
        return sb.toString().trim();
    }

    public static JSONObject getStatusJson(Context ctx, JarvisDbHelper db) {
        JSONObject out = new JSONObject();
        try {
            boolean hotUi = db != null && "1".equals(db.getSetting("hot_ui_enabled", "0"));
            boolean hotExt = db == null || !"0".equals(db.getSetting("hot_extensions_enabled", "1"));
            File uiFile = new File(liveUiDir(ctx), "index.html");
            File cssFile = new File(liveUiDir(ctx), "overrides.css");
            JSONArray extNames = new JSONArray();
            File[] exts = liveExtensionsDir(ctx).listFiles();
            if (exts != null) {
                Arrays.sort(exts, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
                for (File f : exts) if (f.isFile() && f.getName().endsWith(".js")) extNames.put(f.getName());
            }
            JSONArray apps = listMiniAppsArray(ctx);
            JSONArray dTools = readToolsArray(ctx);
            File agyBin = nativeAgyBinary(ctx);
            String agyVer = "";
            if (agyBin.isFile() && agyBin.canExecute()) {
                agyVer = readAgyVersion(agyBin);
            }
            out.put("ok", true)
                    .put("hot_ui_enabled", hotUi && uiFile.isFile())
                    .put("hot_extensions_enabled", hotExt)
                    .put("live_ui_exists", uiFile.isFile())
                    .put("live_ui_bytes", uiFile.isFile() ? uiFile.length() : 0)
                    .put("overrides_css_exists", cssFile.isFile() && cssFile.length() > 0)
                    .put("extensions", extNames)
                    .put("dynamic_tools", dTools)
                    .put("mini_apps", apps)
                    .put("custom_system_rules", loadCustomRulesText(ctx, db))
                    .put("agy_native_installed", agyBin.isFile() && agyBin.canExecute())
                    .put("agy_native_path", agyBin.getAbsolutePath())
                    .put("agy_native_version", agyVer)
                    .put("live_ui_dir", liveUiDir(ctx).getAbsolutePath())
                    .put("live_tools_dir", liveToolsDir(ctx).getAbsolutePath())
                    .put("mini_apps_dir", miniAppsDir(ctx).getAbsolutePath());
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
        }
        return out;
    }

    public static JSONObject handleHotGateTool(Context ctx, JarvisDbHelper db, JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            String op = args.optString("op", "status").trim().toLowerCase(Locale.US);
            if ("status".equals(op)) {
                return getStatusJson(ctx, db);
            }
            if ("seed_ui".equals(op)) {
                return seedLiveUiFromAsset(ctx, db);
            }
            if ("reset_ui".equals(op)) {
                return resetLiveUiToFactory(ctx, db);
            }
            if ("reload_ui".equals(op)) {
                if (db != null) db.setSetting("hot_extensions_enabled", "1");
                UiHostCallback host = uiHostCallback;
                if (host != null) new Handler(Looper.getMainLooper()).post(() -> host.reloadUi(false));
                return out.put("ok", true).put("message", "UI reloaded with live Hot-Gate overrides.");
            }
            if ("write_ui_extension".equals(op)) {
                String fname = args.optString("name", "ext_custom.js").trim().replaceAll("[^A-Za-z0-9_.-]", "");
                String code = args.optString("code", args.optString("content", ""));
                if (fname.isEmpty()) fname = "ext_custom.js";
                if (fname.endsWith(".css") || "overrides.css".equals(fname)) {
                    File dst = new File(liveUiDir(ctx), "overrides.css");
                    writeTextFile(dst, code);
                    if (db != null) db.setSetting("hot_extensions_enabled", "1");
                    UiHostCallback host = uiHostCallback;
                    if (host != null) new Handler(Looper.getMainLooper()).post(() -> host.reloadUi(false));
                    return out.put("ok", true).put("file", dst.getAbsolutePath()).put("reloaded", host != null);
                }
                if (!fname.endsWith(".js")) fname += ".js";
                File dst = new File(liveExtensionsDir(ctx), fname);
                writeTextFile(dst, code);
                if (db != null) db.setSetting("hot_extensions_enabled", "1");
                UiHostCallback host = uiHostCallback;
                if (host != null) new Handler(Looper.getMainLooper()).post(() -> host.reloadUi(false));
                return out.put("ok", true).put("file", dst.getAbsolutePath()).put("reloaded", host != null);
            }
            if ("delete_ui_extension".equals(op)) {
                String fname = args.optString("name", "").trim().replaceAll("[^A-Za-z0-9_.-]", "");
                if ("overrides.css".equals(fname)) {
                    File f = new File(liveUiDir(ctx), "overrides.css");
                    return out.put("ok", !f.exists() || f.delete());
                }
                if (!fname.endsWith(".js")) fname += ".js";
                File f = new File(liveExtensionsDir(ctx), fname);
                return out.put("ok", !f.exists() || f.delete());
            }
            if ("list_tools".equals(op)) {
                return out.put("ok", true).put("tools", readToolsArray(ctx));
            }
            if ("register_tool".equals(op)) {
                String tName = args.optString("name", "").trim().toLowerCase(Locale.US);
                if (!VALID_TOOL_NAME.matcher(tName).matches()) {
                    return out.put("ok", false).put("error", "Invalid tool name (use lowercase letters, digits, underscores, 2-49 chars).");
                }
                if (isReservedBuiltin(tName)) {
                    return out.put("ok", false).put("error", "Cannot override built-in tool: " + tName);
                }
                JSONObject spec = args.optJSONObject("spec");
                if (spec == null) spec = new JSONObject();
                spec.put("name", tName);
                if (!spec.has("description")) spec.put("description", args.optString("description", "Custom runtime tool"));
                if (!spec.has("type")) spec.put("type", args.optString("tool_type", args.has("url") ? "http" : "shell"));
                if (args.has("url")) spec.put("url", args.optString("url"));
                if (args.has("method")) spec.put("method", args.optString("method", "GET"));
                if (args.has("headers") && args.optJSONObject("headers") != null) spec.put("headers", args.optJSONObject("headers"));
                if (args.has("body_template")) spec.put("body_template", args.optString("body_template"));
                if (args.has("command_template")) spec.put("command_template", args.optString("command_template"));
                if (args.has("parameters") && args.optJSONObject("parameters") != null) spec.put("parameters", args.optJSONObject("parameters"));

                JSONArray cur = readToolsArray(ctx);
                JSONArray next = new JSONArray();
                for (int i = 0; i < cur.length(); i++) {
                    JSONObject item = cur.optJSONObject(i);
                    if (item != null && !tName.equals(item.optString("name"))) next.put(item);
                }
                next.put(spec);
                writeToolsArray(ctx, next);
                return out.put("ok", true).put("tool", spec).put("count", next.length());
            }
            if ("remove_tool".equals(op)) {
                String tName = args.optString("name", "").trim();
                JSONArray cur = readToolsArray(ctx);
                JSONArray next = new JSONArray();
                boolean removed = false;
                for (int i = 0; i < cur.length(); i++) {
                    JSONObject item = cur.optJSONObject(i);
                    if (item == null) continue;
                    if (tName.equals(item.optString("name"))) removed = true;
                    else next.put(item);
                }
                writeToolsArray(ctx, next);
                return out.put("ok", removed).put("count", next.length());
            }
            if ("create_mini_app".equals(op)) {
                String slug = args.optString("name", "miniapp").trim().toLowerCase(Locale.US).replaceAll("[^a-z0-9_-]", "_");
                if (!VALID_SLUG.matcher(slug).matches()) slug = "mini_" + System.currentTimeMillis();
                String html = args.optString("code", args.optString("content", ""));
                if (html.trim().isEmpty()) return out.put("ok", false).put("error", "Empty HTML code for mini-app.");
                File appDir = new File(miniAppsDir(ctx), slug);
                if (!appDir.exists()) appDir.mkdirs();
                File htmlFile = new File(appDir, "index.html");
                writeTextFile(htmlFile, html);
                String url = "file://" + htmlFile.getAbsolutePath();
                if (args.optBoolean("launch", false) && uiHostCallback != null) {
                    final String fSlug = slug;
                    new Handler(Looper.getMainLooper()).post(() -> uiHostCallback.openMiniApp(fSlug, url));
                }
                return out.put("ok", true).put("slug", slug).put("path", htmlFile.getAbsolutePath()).put("url", url);
            }
            if ("list_mini_apps".equals(op)) {
                return out.put("ok", true).put("mini_apps", listMiniAppsArray(ctx));
            }
            if ("run_mini_app".equals(op)) {
                String slug = args.optString("name", "").trim().toLowerCase(Locale.US).replaceAll("[^a-z0-9_-]", "_");
                File f = new File(new File(miniAppsDir(ctx), slug), "index.html");
                if (!f.isFile()) return out.put("ok", false).put("error", "Mini-app not found: " + slug);
                String url = "file://" + f.getAbsolutePath();
                if (uiHostCallback != null) {
                    final String fSlug = slug;
                    new Handler(Looper.getMainLooper()).post(() -> uiHostCallback.openMiniApp(fSlug, url));
                }
                return out.put("ok", true).put("slug", slug).put("url", url);
            }
            if ("edit_system_rules".equals(op)) {
                String rules = args.optString("content", args.optString("code", ""));
                File rf = new File(liveToolsDir(ctx), "system_rules.txt");
                writeTextFile(rf, rules);
                if (db != null) db.setSetting("custom_system_rules", rules);
                return out.put("ok", true).put("bytes", rules.length()).put("path", rf.getAbsolutePath());
            }
            return out.put("ok", false).put("error", "Unknown hot_gate op: " + op);
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    /**
     * Zero-Termux Native ARM64 Android Bionic agy Binary Installer.
     * Fetches official manifest, verifies SHA-512, installs to files/home/.local/bin/agy.
     */
    public static JSONObject installAgyNative(Context ctx, ProgressCallback cb) {
        JSONObject out = new JSONObject();
        File tmpFile = new File(nativeLocalBinDir(ctx), ".agy.download." + System.currentTimeMillis());
        try {
            if (cb != null) cb.onProgress(5, "Checking official Antigravity ARM64 manifest...");
            HttpURLConnection mc = (HttpURLConnection) new URL(AGY_ANDROID_MANIFEST_URL).openConnection();
            mc.setConnectTimeout(15000);
            mc.setReadTimeout(20000);
            mc.setRequestProperty("User-Agent", "JarvisOS/8.3");
            int mCode = mc.getResponseCode();
            if (mCode >= 400) {
                return out.put("ok", false).put("error", "Manifest HTTP " + mCode);
            }
            String manBody = new String(readAllBytes(mc.getInputStream()), StandardCharsets.UTF_8);
            JSONObject man = new JSONObject(manBody);
            String version = man.optString("version", "latest");
            String binUrl = man.optString("url", "");
            String expectedSha512 = man.optString("sha512", "").trim().toLowerCase(Locale.US);
            if (binUrl.isEmpty()) {
                return out.put("ok", false).put("error", "Manifest missing download URL");
            }
            if (cb != null) cb.onProgress(12, "Downloading Antigravity CLI v" + version + "...");

            HttpURLConnection dc = (HttpURLConnection) new URL(binUrl).openConnection();
            dc.setConnectTimeout(20000);
            dc.setReadTimeout(60000);
            dc.setInstanceFollowRedirects(true);
            dc.setRequestProperty("User-Agent", "JarvisOS/8.3");
            int dCode = dc.getResponseCode();
            if (dCode >= 400) {
                return out.put("ok", false).put("error", "Binary download HTTP " + dCode);
            }
            long totalBytes = dc.getContentLengthLong();
            MessageDigest md = MessageDigest.getInstance("SHA-512");
            long downloaded = 0;
            int lastReportedPct = 12;
            byte[] buf = new byte[65536];
            try (InputStream is = new BufferedInputStream(dc.getInputStream(), 65536);
                 FileOutputStream fos = new FileOutputStream(tmpFile)) {
                int n;
                while ((n = is.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    md.update(buf, 0, n);
                    downloaded += n;
                    if (totalBytes > 0 && cb != null) {
                        int pct = 12 + (int) ((downloaded * 80L) / totalBytes);
                        if (pct - lastReportedPct >= 5) {
                            lastReportedPct = pct;
                            long mbDone = downloaded / (1024L * 1024L);
                            long mbTot = totalBytes / (1024L * 1024L);
                            cb.onProgress(pct, "Downloading agy (" + mbDone + " / " + mbTot + " MB)...");
                        }
                    }
                }
            }
            if (cb != null) cb.onProgress(93, "Verifying SHA-512 signature...");
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format(Locale.US, "%02x", b & 0xff));
            String actualSha512 = hex.toString();
            if (!expectedSha512.isEmpty() && !expectedSha512.equals(actualSha512)) {
                tmpFile.delete();
                return out.put("ok", false).put("error", "SHA-512 verification failed — aborted cleanly.");
            }

            File dst = nativeAgyBinary(ctx);
            if (dst.exists()) dst.delete();
            if (!tmpFile.renameTo(dst)) {
                return out.put("ok", false).put("error", "Failed to move binary into " + dst.getAbsolutePath());
            }
            dst.setExecutable(true, true);
            dst.setReadable(true, true);
            try { Runtime.getRuntime().exec(new String[]{"chmod", "755", dst.getAbsolutePath()}).waitFor(); } catch (Throwable ignored) {}

            if (cb != null) cb.onProgress(97, "Testing agy binary natively...");
            String verOut = readAgyVersion(dst);
            if (cb != null) cb.onProgress(100, "Installed Antigravity v" + version + " cleanly!");
            return out.put("ok", true)
                    .put("version", version)
                    .put("output", verOut.isEmpty() ? ("Antigravity v" + version + " ready at " + dst.getAbsolutePath()) : verOut)
                    .put("bin_path", dst.getAbsolutePath())
                    .put("bytes", downloaded)
                    .put("sha512_verified", !expectedSha512.isEmpty());
        } catch (Exception e) {
            try { if (tmpFile.exists()) tmpFile.delete(); } catch (Throwable ignored) {}
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    private static String readAgyVersion(File bin) {
        try {
            Process p = new ProcessBuilder(bin.getAbsolutePath(), "--version").redirectErrorStream(true).start();
            byte[] b = readAllBytes(p.getInputStream());
            p.waitFor();
            return new String(b, StandardCharsets.UTF_8).trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static JSONArray listMiniAppsArray(Context ctx) {
        JSONArray arr = new JSONArray();
        try {
            File[] dirs = miniAppsDir(ctx).listFiles();
            if (dirs != null) {
                Arrays.sort(dirs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
                for (File d : dirs) {
                    if (!d.isDirectory()) continue;
                    File idx = new File(d, "index.html");
                    if (idx.isFile()) {
                        arr.put(new JSONObject()
                                .put("slug", d.getName())
                                .put("path", idx.getAbsolutePath())
                                .put("url", "file://" + idx.getAbsolutePath())
                                .put("bytes", idx.length()));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return arr;
    }

    private static JSONArray readToolsArray(Context ctx) {
        try {
            File f = new File(liveToolsDir(ctx), "tools.json");
            if (!f.isFile()) return new JSONArray();
            String s = readTextFile(f).trim();
            if (s.startsWith("[")) return new JSONArray(s);
            if (s.startsWith("{")) {
                JSONObject obj = new JSONObject(s);
                JSONArray arr = obj.optJSONArray("tools");
                return arr != null ? arr : new JSONArray();
            }
        } catch (Throwable ignored) {}
        return new JSONArray();
    }

    private static void writeToolsArray(Context ctx, JSONArray arr) throws Exception {
        File f = new File(liveToolsDir(ctx), "tools.json");
        writeTextFile(f, arr.toString(2));
    }

    private static boolean isReservedBuiltin(String n) {
        return "read_file".equals(n) || "write_file".equals(n) || "edit_file".equals(n)
                || "multi_edit".equals(n) || "find_files".equals(n) || "code_symbols".equals(n)
                || "git_tool".equals(n) || "project_check".equals(n) || "list_files".equals(n)
                || "grep_search".equals(n) || "run_command".equals(n) || "manage_task".equals(n)
                || "search_web".equals(n) || "fetch_url".equals(n) || "browser_action".equals(n)
                || "platform_action".equals(n) || "memory_and_notes".equals(n) || "mcp_call".equals(n)
                || "accessibility_action".equals(n) || "install_git_tool".equals(n)
                || "create_video".equals(n) || "social_campaign".equals(n)
                || "hot_gate".equals(n) || "spawn_subagent".equals(n);
    }

    private static String substituteTemplate(String tpl, JSONObject args, boolean shellSafe) {
        Matcher m = PLACEHOLDER_PAT.matcher(tpl);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1);
            String val = args.has(key) ? String.valueOf(args.opt(key)) : "";
            if (shellSafe) {
                val = "'" + val.replace("'", "'\"'\"'") + "'";
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(val));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String readHeadUtf8(File f, int maxBytes) throws Exception {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(maxBytes, f.length())];
            int n = fis.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
        }
    }

    private static String readTextFile(File f) throws Exception {
        try (FileInputStream fis = new FileInputStream(f)) {
            return new String(readAllBytes(fis), StandardCharsets.UTF_8);
        }
    }

    private static void writeTextFile(File f, String text) throws Exception {
        if (f.getParentFile() != null && !f.getParentFile().exists()) f.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
        }
    }

    private static byte[] readAllBytes(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
