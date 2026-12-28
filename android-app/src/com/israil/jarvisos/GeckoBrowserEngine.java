package com.israil.jarvisos;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.View;
import android.webkit.CookieManager;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoDisplay;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.StorageController;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebExtensionController;
import org.mozilla.geckoview.WebResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Full Mozilla GeckoView Engine (Firefox/Gecko 130) powering BOTH:
 * 1) Visible Built-In Browser with real WebExtensions (.xpi / manifest.json / userscripts) & Google login support
 * 2) Silent Offscreen Headless GeckoSession (1280x720 SurfaceTexture display, setActive(true), no UI required!)
 */
public class GeckoBrowserEngine {
    public interface Listener {
        void onUrlChanged(String url);
        void onConsoleLog(String line);
        void onSavedSitesChanged(String domainsJson);
    }

    private static final String BUILTIN_EXT_ID = "jarvis-automation@jarvisos.local";
    private static final String BUILTIN_NATIVE_APP = "jarvis_os_ext";
    private static GeckoRuntime sRuntime;

    private final Context appCtx;
    private final JarvisDbHelper db;
    private final Handler mainHandler;
    private final Listener listener;
    private final GeckoView geckoView;

    private GeckoSession visibleSession;
    private GeckoSession headlessSession;
    private SurfaceTexture headlessTex;
    private Surface headlessSurface;
    private GeckoDisplay headlessDisplay;

    private volatile WebExtension builtInExt;
    private volatile WebExtension.Port bgPort;
    private volatile String lastVisibleUrl = "about:blank";
    private volatile String lastHeadlessUrl = "about:blank";
    private volatile boolean visibleCanGoBack = false;
    private volatile boolean headlessCanGoBack = false;
    private volatile boolean isVisibleShown = false;
    private volatile String lastDownloadedPath = "";

    private volatile CountDownLatch visiblePageLatch;
    private volatile CountDownLatch headlessPageLatch;
    private final CountDownLatch portReadyLatch = new CountDownLatch(1);
    private final AtomicInteger seqCounter = new AtomicInteger(1);
    private final Map<String, PendingRpc> pendingRpcs = new ConcurrentHashMap<>();

    private static final class PendingRpc {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<JSONObject> result = new AtomicReference<>();
    }

    private final Object initLock = new Object();
    private volatile boolean initialized = false;
    private volatile boolean initializing = false;
    private final CountDownLatch initLatch = new CountDownLatch(1);

    public GeckoBrowserEngine(Context ctx, JarvisDbHelper db, Handler mainHandler, Listener listener) {
        this.appCtx = ctx.getApplicationContext();
        this.db = db;
        this.mainHandler = mainHandler != null ? mainHandler : new Handler(Looper.getMainLooper());
        this.listener = listener;
        this.geckoView = new GeckoView(ctx);
        this.geckoView.setVisibility(View.GONE);
        // Defer heavy GeckoRuntime/WebExtension boot off MainActivity.onCreate() so UI opens immediately (<1s)
        this.mainHandler.postDelayed(this::ensureInitializedAsync, 2500L);
    }

    private void ensureInitializedAsync() {
        if (initialized || initializing) return;
        mainHandler.post(this::initEngineOnMain);
    }

    private boolean ensureInitializedSync(int waitMs) {
        if (initialized) return true;
        ensureInitializedAsync();
        try {
            return initLatch.await(waitMs, TimeUnit.MILLISECONDS) && initialized;
        } catch (InterruptedException e) {
            return initialized;
        }
    }

    public GeckoView getView() {
        return geckoView;
    }

    public String getCurrentUrl() {
        if (isVisibleShown && lastVisibleUrl != null && !"about:blank".equals(lastVisibleUrl)) {
            return lastVisibleUrl;
        }
        if (lastHeadlessUrl != null && !"about:blank".equals(lastHeadlessUrl)) {
            return lastHeadlessUrl;
        }
        return lastVisibleUrl == null ? "" : lastVisibleUrl;
    }

    public String getLastDownloadedPath() {
        return lastDownloadedPath == null ? "" : lastDownloadedPath;
    }

    public boolean canVisibleGoBack() {
        return visibleCanGoBack && geckoView.getVisibility() == View.VISIBLE;
    }

    public void goVisibleBack() {
        mainHandler.post(() -> {
            if (visibleSession != null) visibleSession.goBack();
        });
    }

    private void initEngineOnMain() {
        synchronized (initLock) {
            if (initialized || initializing) return;
            initializing = true;
        }
        try {
            if (sRuntime == null) {
                GeckoRuntimeSettings.Builder rb = new GeckoRuntimeSettings.Builder()
                        .javaScriptEnabled(true)
                        .extensionsWebAPIEnabled(true)
                        .extensionsProcessEnabled(true)
                        .consoleOutput(true)
                        .loginAutofillEnabled(true)
                        .preferredColorScheme(GeckoRuntimeSettings.COLOR_SCHEME_DARK)
                        .allowInsecureConnections(GeckoRuntimeSettings.ALLOW_ALL);
                sRuntime = GeckoRuntime.create(appCtx, rb.build());
            }

            WebExtensionController extCtrl = sRuntime.getWebExtensionController();
            extCtrl.setPromptDelegate(new WebExtensionController.PromptDelegate() {
                @Override
                public GeckoResult<AllowOrDeny> onInstallPrompt(WebExtension ext) {
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW);
                }

                @Override
                public GeckoResult<AllowOrDeny> onInstallPrompt(WebExtension ext, String[] permissions, String[] origins) {
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW);
                }

                @Override
                public GeckoResult<AllowOrDeny> onUpdatePrompt(WebExtension cur, WebExtension upd, String[] newPerms, String[] newOrigins) {
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW);
                }

                @Override
                public GeckoResult<AllowOrDeny> onOptionalPrompt(WebExtension ext, String[] permissions, String[] origins) {
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW);
                }
            });

            GeckoSessionSettings visSettings = new GeckoSessionSettings.Builder()
                    .usePrivateMode(false)
                    .allowJavascript(true)
                    .suspendMediaWhenInactive(false)
                    .build();
            visibleSession = createConfiguredSession(visSettings, true);
            visibleSession.open(sRuntime);
            geckoView.setSession(visibleSession);

            GeckoSessionSettings headSettings = new GeckoSessionSettings.Builder()
                    .usePrivateMode(false)
                    .allowJavascript(true)
                    .suspendMediaWhenInactive(false)
                    .build();
            headlessSession = createConfiguredSession(headSettings, false);
            headlessSession.open(sRuntime);
            headlessTex = new SurfaceTexture(0);
            headlessTex.setDefaultBufferSize(1280, 720);
            headlessSurface = new Surface(headlessTex);
            headlessDisplay = headlessSession.acquireDisplay();
            headlessDisplay.surfaceChanged(new GeckoDisplay.SurfaceInfo.Builder(headlessSurface).size(1280, 720).build());
            headlessSession.setActive(true);
            extCtrl.setTabActive(headlessSession, true);

            extCtrl.ensureBuiltIn("resource://android/assets/jarvis_gecko_ext/", BUILTIN_EXT_ID)
                    .accept(ext -> {
                        builtInExt = ext;
                        if (ext != null) {
                            attachBuiltInMessaging(ext);
                            syncDbUserscriptsIntoExtension();
                        }
                    }, err -> {
                        if (listener != null) listener.onConsoleLog("ERROR: Built-in WebExtension init failed: " + err);
                    });
            initialized = true;
        } catch (Throwable t) {
            if (listener != null) listener.onConsoleLog("ERROR: GeckoView init failed: " + t.getMessage());
        } finally {
            initializing = false;
            initLatch.countDown();
        }
    }

    private void attachBuiltInMessaging(WebExtension ext) {
        ext.setMessageDelegate(new WebExtension.MessageDelegate() {
            @Override
            public void onConnect(WebExtension.Port port) {
                bgPort = port;
                port.setDelegate(new WebExtension.PortDelegate() {
                    @Override
                    public void onPortMessage(Object message, WebExtension.Port p) {
                        handlePortResponse(message);
                    }

                    @Override
                    public void onDisconnect(WebExtension.Port p) {
                        if (bgPort == p) bgPort = null;
                    }
                });
                portReadyLatch.countDown();
            }

            @Override
            public GeckoResult<Object> onMessage(String nativeApp, Object message, WebExtension.MessageSender sender) {
                handlePortResponse(message);
                return GeckoResult.fromValue("ok");
            }
        }, BUILTIN_NATIVE_APP);
    }

    private void handlePortResponse(Object message) {
        try {
            JSONObject obj = (message instanceof JSONObject)
                    ? (JSONObject) message
                    : new JSONObject(String.valueOf(message));
            String reqId = obj.optString("id", "");
            if (!reqId.isEmpty()) {
                PendingRpc p = pendingRpcs.remove(reqId);
                if (p != null) {
                    p.result.set(obj);
                    p.latch.countDown();
                }
            }
        } catch (Exception ignored) {}
    }

    private GeckoSession createConfiguredSession(GeckoSessionSettings settings, final boolean isVisible) {
        GeckoSession s = new GeckoSession(settings);
        s.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
            @Override
            public void onLocationChange(GeckoSession session, String url,
                                         List<GeckoSession.PermissionDelegate.ContentPermission> perms,
                                         Boolean hasUserGesture) {
                if (url != null && !url.isEmpty()) {
                    if (isVisible) {
                        lastVisibleUrl = url;
                        if (isVisibleShown && listener != null) listener.onUrlChanged(url);
                    } else {
                        lastHeadlessUrl = url;
                    }
                }
            }

            @Override
            public void onCanGoBack(GeckoSession session, boolean canGoBack) {
                if (isVisible) visibleCanGoBack = canGoBack;
                else headlessCanGoBack = canGoBack;
            }

            @Override
            public GeckoResult<AllowOrDeny> onLoadRequest(GeckoSession session, LoadRequest request) {
                return GeckoResult.fromValue(AllowOrDeny.ALLOW);
            }

            @Override
            public GeckoResult<GeckoSession> onNewSession(GeckoSession session, String uri) {
                // Keep OAuth popups & target=_blank tabs cleanly inside the same GeckoSession so automation doesn't lose state
                if (uri != null && uri.startsWith("http")) {
                    session.loadUri(uri);
                }
                return null;
            }
        });

        s.setProgressDelegate(new GeckoSession.ProgressDelegate() {
            @Override
            public void onPageStop(GeckoSession session, boolean success) {
                CountDownLatch latch = isVisible ? visiblePageLatch : headlessPageLatch;
                if (latch != null) latch.countDown();
                String cur = isVisible ? lastVisibleUrl : lastHeadlessUrl;
                if (success && cur != null && cur.startsWith("http")) {
                    new Thread(() -> dumpAndPersistCookiesForUrl(cur)).start();
                }
            }
        });

        s.setContentDelegate(new GeckoSession.ContentDelegate() {
            @Override
            public void onExternalResponse(GeckoSession session, WebResponse response) {
                if (response == null || response.body == null) return;
                new Thread(() -> saveWebResponseToDownloads(response)).start();
            }

            @Override
            public void onCrash(GeckoSession session) {
                if (listener != null) listener.onConsoleLog("ERROR: Gecko content process crashed; recovering session.");
                mainHandler.post(() -> {
                    try {
                        if (!session.isOpen() && sRuntime != null) session.open(sRuntime);
                    } catch (Throwable ignored) {}
                });
            }
        });

        s.setPermissionDelegate(new GeckoSession.PermissionDelegate() {
            @Override
            public void onAndroidPermissionsRequest(GeckoSession session, String[] permissions, Callback callback) {
                if (callback != null) callback.grant();
            }

            @Override
            public GeckoResult<Integer> onContentPermissionRequest(GeckoSession session, ContentPermission perm) {
                return GeckoResult.fromValue(ContentPermission.VALUE_ALLOW);
            }
        });
        return s;
    }

    private void saveWebResponseToDownloads(WebResponse response) {
        try {
            String rawName = "jarvis-download.bin";
            String disp = response.headers != null ? response.headers.get("Content-Disposition") : null;
            if (disp != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("filename=\"?([^\";]+)\"?").matcher(disp);
                if (m.find()) rawName = m.group(1);
            } else if (response.uri != null && response.uri.startsWith("http")) {
                String seg = Uri.parse(response.uri).getLastPathSegment();
                if (seg != null && !seg.trim().isEmpty()) rawName = seg;
            }
            String safeName = rawName.replaceAll("[^a-zA-Z0-9._-]", "_");
            File dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dlDir != null && (dlDir.exists() || dlDir.mkdirs())) {
                File out = new File(dlDir, safeName);
                try (InputStream is = response.body; FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[16384];
                    int r;
                    while ((r = is.read(buf)) != -1) fos.write(buf, 0, r);
                }
                lastDownloadedPath = out.getAbsolutePath();
                mainHandler.post(() -> Toast.makeText(appCtx, "Downloaded -> Download/" + safeName, Toast.LENGTH_LONG).show());
            }
        } catch (Throwable t) {
            if (listener != null) listener.onConsoleLog("ERROR: Download failed: " + t.getMessage());
        }
    }

    public void showVisibleBrowser(boolean visible, String url) {
        mainHandler.post(() -> {
            if (visible && !initialized) initEngineOnMain();
            isVisibleShown = visible;
            geckoView.setVisibility(visible ? View.VISIBLE : View.GONE);
            try {
                WebExtensionController extCtrl = sRuntime != null ? sRuntime.getWebExtensionController() : null;
                if (visible) {
                    if (headlessSession != null) headlessSession.setActive(false);
                    if (visibleSession != null) visibleSession.setActive(true);
                    if (extCtrl != null && visibleSession != null) extCtrl.setTabActive(visibleSession, true);
                    if (extCtrl != null && headlessSession != null) extCtrl.setTabActive(headlessSession, false);
                    if (url != null && !url.trim().isEmpty() && visibleSession != null) {
                        visibleSession.loadUri(url.trim());
                    }
                } else {
                    if (visibleSession != null) visibleSession.setActive(false);
                    if (headlessSession != null) headlessSession.setActive(true);
                    if (extCtrl != null && headlessSession != null) extCtrl.setTabActive(headlessSession, true);
                    if (extCtrl != null && visibleSession != null) extCtrl.setTabActive(visibleSession, false);
                }
            } catch (Throwable ignored) {}
        });
    }

    private JSONObject callExtPort(JSONObject cmd, int timeoutMs) {
        try {
            if (bgPort == null) {
                portReadyLatch.await(4, TimeUnit.SECONDS);
            }
            WebExtension.Port port = bgPort;
            if (port == null) {
                return new JSONObject().put("ok", false).put("error", "Jarvis GeckoView WebExtension bridge still initializing — retry in 1s.");
            }
            String reqId = "rpc_" + seqCounter.getAndIncrement();
            cmd.put("id", reqId);
            PendingRpc pending = new PendingRpc();
            pendingRpcs.put(reqId, pending);
            mainHandler.post(() -> {
                try {
                    port.postMessage(cmd);
                } catch (Throwable t) {
                    try {
                        pending.result.set(new JSONObject().put("ok", false).put("error", t.getMessage()));
                    } catch (Exception ignored) {}
                    pending.latch.countDown();
                }
            });
            boolean done = pending.latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            pendingRpcs.remove(reqId);
            if (!done || pending.result.get() == null) {
                return new JSONObject().put("ok", false).put("error", "Browser script timed out after " + timeoutMs + "ms");
            }
            return pending.result.get();
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public String runBrowserAction(String op, String url, String ref, String text, String script) {
        try {
            ensureInitializedSync(8000);
            boolean useVisible = isVisibleShown && !"headless".equalsIgnoreCase(ref);
            GeckoSession targetSession = useVisible ? visibleSession : headlessSession;
            if (targetSession == null) {
                return "{\"ok\":false,\"error\":\"GeckoView session not initialized\"}";
            }

            // Ensure target session is marked active for WebExtension tabs.query({active:true})
            CountDownLatch prep = new CountDownLatch(1);
            CountDownLatch loadWait = new CountDownLatch(1);
            final boolean isOpenOp = "open".equals(op) && url != null && !url.trim().isEmpty();
            mainHandler.post(() -> {
                try {
                    WebExtensionController ec = sRuntime != null ? sRuntime.getWebExtensionController() : null;
                    if (useVisible) {
                        if (headlessSession != null) headlessSession.setActive(false);
                        if (visibleSession != null) visibleSession.setActive(true);
                        if (ec != null && visibleSession != null) ec.setTabActive(visibleSession, true);
                    } else {
                        if (visibleSession != null) visibleSession.setActive(false);
                        if (headlessSession != null) headlessSession.setActive(true);
                        if (ec != null && headlessSession != null) ec.setTabActive(headlessSession, true);
                    }
                    if (isOpenOp) {
                        if (useVisible) visiblePageLatch = loadWait;
                        else headlessPageLatch = loadWait;
                        targetSession.loadUri(url.trim());
                    }
                } catch (Throwable ignored) {
                } finally {
                    prep.countDown();
                }
            });
            prep.await(3, TimeUnit.SECONDS);

            if ("back".equals(op)) {
                mainHandler.post(() -> { try { targetSession.goBack(); } catch (Throwable ignored) {} });
                Thread.sleep(700);
                JSONObject res = callExtPort(new JSONObject()
                        .put("cmd", "dom_op").put("op", "snapshot")
                        .put("targetUrl", useVisible ? lastVisibleUrl : lastHeadlessUrl), 12000);
                return res.toString();
            }

            if (isOpenOp) {
                loadWait.await(15, TimeUnit.SECONDS);
                Thread.sleep(350);
                JSONObject res = callExtPort(new JSONObject()
                        .put("cmd", "dom_op").put("op", "snapshot")
                        .put("targetUrl", url.trim()), 12000);
                res.put("headless_mode", !useVisible);
                return res.toString();
            }

            if ("cookies_dump".equals(op) || "cookies_status".equals(op)) {
                JSONObject res = callExtPort(new JSONObject().put("cmd", "get_cookies")
                        .put("url", url != null ? url : "")
                        .put("domain", text != null ? text : ""), 10000);
                res.put("headless_mode", !useVisible);
                return res.toString();
            }

            if ("clear_cookies".equals(op)) {
                return clearSiteCookies(url != null && !url.isEmpty() ? url : text).toString();
            }

            String targetUrl = (url != null && url.startsWith("http")) ? url : (useVisible ? lastVisibleUrl : lastHeadlessUrl);
            JSONObject cmd = new JSONObject()
                    .put("cmd", "dom_op")
                    .put("op", op == null ? "snapshot" : op)
                    .put("ref", ref == null ? "" : ref)
                    .put("text", text == null ? "" : text)
                    .put("script", script == null ? "" : script)
                    .put("targetUrl", targetUrl == null ? "" : targetUrl);
            JSONObject res = callExtPort(cmd, 15000);
            res.put("headless_mode", !useVisible);
            if (!lastDownloadedPath.isEmpty()) res.put("last_download", lastDownloadedPath);
            return res.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(t.getMessage())) + "}";
        }
    }

    public JSONObject saveSessionCookies(String rawUrl, String cookieHeaderOrJson) {
        try {
            String useUrl = (rawUrl != null && !rawUrl.trim().isEmpty()) ? rawUrl.trim() : getCurrentUrl();
            if (useUrl == null || !useUrl.startsWith("http")) {
                useUrl = "https://" + (rawUrl == null ? "" : rawUrl.trim());
            }
            String trimmed = cookieHeaderOrJson == null ? "" : cookieHeaderOrJson.trim();
            if (!trimmed.isEmpty()) {
                JSONObject req = new JSONObject().put("cmd", "set_cookies").put("url", useUrl);
                if (trimmed.startsWith("[")) {
                    req.put("cookies", new JSONArray(trimmed));
                } else {
                    req.put("cookie_header", trimmed);
                }
                callExtPort(req, 8000);
            }
            return dumpAndPersistCookiesForUrl(useUrl);
        } catch (Exception e) {
            try { return new JSONObject().put("ok", false).put("error", e.getMessage()); } catch (Exception ex) { return new JSONObject(); }
        }
    }

    public JSONObject dumpAndPersistCookiesForUrl(String useUrl) {
        try {
            JSONObject dump = callExtPort(new JSONObject().put("cmd", "get_cookies"), 8000);
            JSONObject byDomain = dump.optJSONObject("by_domain");
            JSONArray cookiesArr = dump.optJSONArray("cookies");
            CookieManager cm = CookieManager.getInstance();
            JSONArray savedArr = new JSONArray();
            if (cookiesArr != null) {
                Map<String, StringBuilder> perDomHeaders = new ConcurrentHashMap<>();
                for (int i = 0; i < cookiesArr.length(); i++) {
                    JSONObject c = cookiesArr.optJSONObject(i);
                    if (c == null) continue;
                    String dom = c.optString("domain", "").replaceFirst("^\\.", "").toLowerCase(Locale.US);
                    if (dom.isEmpty()) continue;
                    String kv = c.optString("name", "") + "=" + c.optString("value", "");
                    perDomHeaders.computeIfAbsent(dom, k -> new StringBuilder());
                    StringBuilder sb = perDomHeaders.get(dom);
                    if (sb.length() > 0) sb.append("; ");
                    sb.append(kv);
                    cm.setCookie((c.optBoolean("secure", true) ? "https://" : "http://") + dom + "/", kv);
                }
                cm.flush();
                JSONObject vaultObj = new JSONObject();
                String existingVault = db.getSecret("gecko_cookies_vault");
                if (existingVault != null && !existingVault.isEmpty()) {
                    try { vaultObj = new JSONObject(existingVault); } catch (Exception ignored) {}
                }
                for (Map.Entry<String, StringBuilder> e : perDomHeaders.entrySet()) {
                    vaultObj.put(e.getKey(), e.getValue().toString());
                }
                db.setSecret("gecko_cookies_vault", vaultObj.toString());
            }

            if (byDomain != null) {
                JSONArray names = byDomain.names();
                if (names != null) {
                    for (int i = 0; i < names.length(); i++) {
                        String d = names.getString(i);
                        int cnt = byDomain.optInt(d, 0);
                        if (cnt <= 0) continue;
                        savedArr.put(new JSONObject()
                                .put("domain", d)
                                .put("url", "https://" + d)
                                .put("cookies_count", cnt)
                                .put("headless_ready", true)
                                .put("engine", "geckoview"));
                    }
                }
                db.setSetting("browser_saved_sites", savedArr.toString());
                if (listener != null) listener.onSavedSitesChanged(savedArr.toString());
            }

            String host = useUrl != null && useUrl.startsWith("http") ? Uri.parse(useUrl).getHost() : "";
            int hostCnt = (byDomain != null && host != null) ? byDomain.optInt(host.replaceFirst("^www\\.", ""), dump.optInt("count", 0)) : dump.optInt("count", 0);
            return new JSONObject()
                    .put("ok", true)
                    .put("domain", host == null ? "all" : host)
                    .put("cookies_count", hostCnt)
                    .put("total_cookies", dump.optInt("count", 0))
                    .put("engine", "geckoview")
                    .put("saved_sites", savedArr);
        } catch (Exception e) {
            try { return new JSONObject().put("ok", false).put("error", e.getMessage()); } catch (Exception ex) { return new JSONObject(); }
        }
    }

    public JSONObject clearSiteCookies(String hostOrUrl) {
        try {
            String host = hostOrUrl == null ? "" : hostOrUrl.trim().toLowerCase(Locale.US);
            if (host.startsWith("http")) {
                String h = Uri.parse(host).getHost();
                if (h != null) host = h.toLowerCase(Locale.US);
            }
            callExtPort(new JSONObject().put("cmd", "clear_cookies").put("domain", host), 8000);
            if (sRuntime != null) {
                if (host.isEmpty()) sRuntime.getStorageController().clearData(StorageController.ClearFlags.COOKIES | StorageController.ClearFlags.SITE_DATA);
                else sRuntime.getStorageController().clearDataFromHost(host, StorageController.ClearFlags.COOKIES | StorageController.ClearFlags.DOM_STORAGES);
            }
            return dumpAndPersistCookiesForUrl("");
        } catch (Exception e) {
            try { return new JSONObject().put("ok", false).put("error", e.getMessage()); } catch (Exception ex) { return new JSONObject(); }
        }
    }

    public String listSavedSitesJson() {
        String s = db.getSetting("browser_saved_sites", "[]");
        return (s == null || s.isEmpty()) ? "[]" : s;
    }

    public JSONObject installExtensionOrUserscript(String nameOrSource, String codeOrUrl) {
        try {
            ensureInitializedSync(8000);
            String src = codeOrUrl == null ? "" : codeOrUrl.trim();
            String nm = nameOrSource == null ? "" : nameOrSource.trim();
            if (src.isEmpty()) src = nm;
            String low = src.toLowerCase(Locale.US);

            // 1. Direct .xpi URL or local .xpi file
            if (low.endsWith(".xpi") || low.startsWith("resource://")) {
                String installUri = src;
                if (!src.contains("://")) installUri = "file://" + new File(src).getAbsolutePath();
                return installGeckoXpiSync(installUri, nm);
            }

            // 2. Local .zip / .crx / folder extension -> convert/pack into valid .xpi and install natively!
            File localFile = new File(src.startsWith("file://") ? src.substring(7) : src);
            if (localFile.exists() && (low.endsWith(".zip") || low.endsWith(".crx") || localFile.isDirectory())) {
                File packed = packArchiveOrDirToXpi(localFile, nm);
                return installGeckoXpiSync("file://" + packed.getAbsolutePath(), nm);
            }

            // 3. Remote .user.js fetch or raw JavaScript Userscript -> persistent WebExtension userscript runner!
            String jsCode = src;
            String matchRule = "*";
            if (src.startsWith("http://") || src.startsWith("https://")) {
                jsCode = fetchTextUrl(src);
                if (jsCode.isEmpty()) {
                    return new JSONObject().put("ok", false).put("error", "Could not download extension/userscript from URL");
                }
            }
            java.util.regex.Matcher mm = java.util.regex.Pattern.compile("@match\\s+\\S*?([^\\s*]+)").matcher(jsCode);
            if (mm.find()) {
                String candidate = mm.group(1).replace("https://", "").replace("http://", "").replace("/", "");
                if (!candidate.isEmpty() && candidate.length() > 2) matchRule = candidate;
            }
            java.util.regex.Matcher nmMatch = java.util.regex.Pattern.compile("@name\\s+(.+)").matcher(jsCode);
            if (nm.isEmpty() && nmMatch.find()) nm = nmMatch.group(1).trim();
            if (nm.isEmpty()) nm = "Jarvis Script " + (System.currentTimeMillis() % 10000);

            String id = "us_" + nm.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "_");
            JSONObject resp = callExtPort(new JSONObject()
                    .put("cmd", "userscript")
                    .put("action", "add")
                    .put("script_id", id)
                    .put("name", nm)
                    .put("match", matchRule)
                    .put("code", jsCode), 8000);
            persistUserscriptInDb(id, nm, matchRule, jsCode, true);
            return new JSONObject()
                    .put("ok", resp.optBoolean("ok", true))
                    .put("type", "userscript")
                    .put("id", id)
                    .put("name", nm)
                    .put("match", matchRule)
                    .put("message", "Installed persistent headless Userscript '" + nm + "'!");
        } catch (Throwable t) {
            try { return new JSONObject().put("ok", false).put("error", String.valueOf(t.getMessage())); } catch (Exception ex) { return new JSONObject(); }
        }
    }

    private JSONObject installGeckoXpiSync(String installUri, String label) throws Exception {
        if (sRuntime == null) return new JSONObject().put("ok", false).put("error", "GeckoRuntime not ready");
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<WebExtension> installedRef = new AtomicReference<>();
        AtomicReference<Throwable> errRef = new AtomicReference<>();
        mainHandler.post(() -> sRuntime.getWebExtensionController().install(installUri)
                .accept(ext -> { installedRef.set(ext); latch.countDown(); },
                        err -> { errRef.set(err); latch.countDown(); }));
        if (!latch.await(25, TimeUnit.SECONDS)) {
            return new JSONObject().put("ok", false).put("error", "Extension install timed out");
        }
        if (errRef.get() != null || installedRef.get() == null) {
            return new JSONObject().put("ok", false).put("error", errRef.get() != null ? errRef.get().getMessage() : "Install failed");
        }
        WebExtension ext = installedRef.get();
        String nm = (ext.metaData != null && ext.metaData.name != null) ? ext.metaData.name : (label.isEmpty() ? ext.id : label);
        return new JSONObject().put("ok", true).put("type", "gecko_webextension").put("id", ext.id).put("name", nm)
                .put("message", "Installed real GeckoView WebExtension: " + nm);
    }

    private File packArchiveOrDirToXpi(File src, String nm) throws Exception {
        File outDir = new File(appCtx.getFilesDir(), "jarvis_gecko_exts");
        if (!outDir.exists()) outDir.mkdirs();
        String slug = (nm == null || nm.isEmpty() ? src.getName() : nm).toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "_");
        File outXpi = new File(outDir, slug + ".xpi");
        List<ZipEntryBytes> entries = new ArrayList<>();
        if (src.isDirectory()) {
            collectDirFiles(src, src, entries);
        } else {
            byte[] raw = readAllBytes(new FileInputStream(src));
            // Strip Chromium CRX2/CRX3 header by finding PK\x03\x04 ZIP magic
            int pk = 0;
            if (raw.length > 4 && raw[0] == 'C' && raw[1] == 'r' && raw[2] == '2' && raw[3] == '4') {
                for (int i = 4; i + 3 < raw.length; i++) {
                    if (raw[i] == 0x50 && raw[i + 1] == 0x4B && raw[i + 2] == 0x03 && raw[i + 3] == 0x04) {
                        pk = i;
                        break;
                    }
                }
            }
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(raw, pk, raw.length - pk))) {
                ZipEntry ze;
                while ((ze = zis.getNextEntry()) != null) {
                    if (ze.isDirectory()) continue;
                    entries.add(new ZipEntryBytes(ze.getName(), readAllBytesNoClose(zis)));
                }
            }
        }
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(outXpi))) {
            for (ZipEntryBytes e : entries) {
                byte[] data = e.bytes;
                if ("manifest.json".equalsIgnoreCase(e.name)) {
                    try {
                        JSONObject mj = new JSONObject(new String(data, StandardCharsets.UTF_8));
                        JSONObject bss = mj.optJSONObject("browser_specific_settings");
                        if (bss == null) bss = new JSONObject();
                        JSONObject gk = bss.optJSONObject("gecko");
                        if (gk == null) gk = new JSONObject();
                        if (!gk.has("id")) gk.put("id", slug + "@jarvisos.local");
                        bss.put("gecko", gk);
                        mj.put("browser_specific_settings", bss);
                        data = mj.toString(2).getBytes(StandardCharsets.UTF_8);
                    } catch (Exception ignored) {}
                }
                zos.putNextEntry(new ZipEntry(e.name));
                zos.write(data);
                zos.closeEntry();
            }
        }
        return outXpi;
    }

    private static final class ZipEntryBytes {
        final String name;
        final byte[] bytes;
        ZipEntryBytes(String n, byte[] b) { this.name = n; this.bytes = b; }
    }

    private void collectDirFiles(File base, File cur, List<ZipEntryBytes> out) throws Exception {
        File[] children = cur.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (f.isDirectory()) collectDirFiles(base, f, out);
            else {
                String rel = base.toURI().relativize(f.toURI()).getPath();
                out.add(new ZipEntryBytes(rel, readAllBytes(new FileInputStream(f))));
            }
        }
    }

    private byte[] readAllBytes(InputStream is) throws Exception {
        try (InputStream in = is) { return readAllBytesNoClose(in); }
    }

    private byte[] readAllBytesNoClose(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) != -1) bos.write(buf, 0, r);
        return bos.toByteArray();
    }

    private String fetchTextUrl(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(12000);
            c.setRequestProperty("User-Agent", "JarvisOS/8.4.4");
            if (c.getResponseCode() >= 400) return "";
            return new String(readAllBytes(c.getInputStream()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private void persistUserscriptInDb(String id, String nm, String match, String code, boolean enabled) {
        try {
            JSONArray arr = new JSONArray(db.getSetting("browser_userscripts", "[]"));
            JSONArray next = new JSONArray();
            next.put(new JSONObject().put("id", id).put("name", nm).put("match", match).put("code", code).put("enabled", enabled));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !id.equals(o.optString("id", ""))) next.put(o);
            }
            db.setSetting("browser_userscripts", next.toString());
        } catch (Exception ignored) {}
    }

    private void syncDbUserscriptsIntoExtension() {
        new Thread(() -> {
            try {
                JSONArray arr = new JSONArray(db.getSetting("browser_userscripts", "[]"));
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null || !o.optBoolean("enabled", true)) continue;
                    callExtPort(new JSONObject()
                            .put("cmd", "userscript").put("action", "add")
                            .put("script_id", o.optString("id", ""))
                            .put("name", o.optString("name", ""))
                            .put("match", o.optString("match", "*"))
                            .put("code", o.optString("code", "")), 5000);
                }
            } catch (Exception ignored) {}
        }).start();
    }

    public String listExtensionsJson() {
        JSONObject root = new JSONObject();
        JSONArray exts = new JSONArray();
        try {
            if (sRuntime != null) {
                CountDownLatch l = new CountDownLatch(1);
                AtomicReference<List<WebExtension>> ref = new AtomicReference<>();
                mainHandler.post(() -> sRuntime.getWebExtensionController().list()
                        .accept(list -> { ref.set(list); l.countDown(); }, err -> l.countDown()));
                l.await(6, TimeUnit.SECONDS);
                if (ref.get() != null) {
                    for (WebExtension e : ref.get()) {
                        String nm = (e.metaData != null && e.metaData.name != null) ? e.metaData.name : e.id;
                        String ver = (e.metaData != null && e.metaData.version != null) ? e.metaData.version : "1.0";
                        boolean en = e.metaData == null || e.metaData.enabled;
                        exts.put(new JSONObject()
                                .put("id", e.id)
                                .put("name", nm)
                                .put("version", ver)
                                .put("builtin", e.isBuiltIn)
                                .put("enabled", en)
                                .put("type", "webextension"));
                    }
                }
            }
            JSONArray us = new JSONArray(db.getSetting("browser_userscripts", "[]"));
            for (int i = 0; i < us.length(); i++) {
                JSONObject o = us.optJSONObject(i);
                if (o == null) continue;
                exts.put(new JSONObject()
                        .put("id", o.optString("id", ""))
                        .put("name", o.optString("name", "Userscript"))
                        .put("version", "script")
                        .put("match", o.optString("match", "*"))
                        .put("builtin", false)
                        .put("enabled", o.optBoolean("enabled", true))
                        .put("type", "userscript"));
            }
            root.put("ok", true);
            root.put("engine", "Mozilla GeckoView 130 (Headless + WebExtensions)");
            root.put("headless_ready", headlessSession != null && bgPort != null);
            root.put("items", exts);
        } catch (Exception e) {
            try { root.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return root.toString();
    }

    public String toggleOrRemoveExtension(String extId, String action) {
        try {
            String act = action == null ? "toggle" : action.trim().toLowerCase(Locale.US);
            if (extId != null && extId.startsWith("us_")) {
                JSONArray us = new JSONArray(db.getSetting("browser_userscripts", "[]"));
                JSONArray next = new JSONArray();
                for (int i = 0; i < us.length(); i++) {
                    JSONObject o = us.optJSONObject(i);
                    if (o == null) continue;
                    if (extId.equals(o.optString("id", ""))) {
                        if ("remove".equals(act) || "uninstall".equals(act)) continue;
                        o.put("enabled", !o.optBoolean("enabled", true));
                    }
                    next.put(o);
                }
                db.setSetting("browser_userscripts", next.toString());
                callExtPort(new JSONObject().put("cmd", "userscript")
                        .put("action", ("remove".equals(act) || "uninstall".equals(act)) ? "remove" : "toggle")
                        .put("script_id", extId), 6000);
                return listExtensionsJson();
            }
            if (sRuntime != null && extId != null && !BUILTIN_EXT_ID.equals(extId)) {
                CountDownLatch l = new CountDownLatch(1);
                mainHandler.post(() -> sRuntime.getWebExtensionController().list().accept(list -> {
                    if (list != null) {
                        for (WebExtension e : list) {
                            if (extId.equals(e.id)) {
                                if ("remove".equals(act) || "uninstall".equals(act)) {
                                    sRuntime.getWebExtensionController().uninstall(e).accept(v -> l.countDown(), er -> l.countDown());
                                } else {
                                    boolean cur = e.metaData == null || e.metaData.enabled;
                                    GeckoResult<WebExtension> gr = cur
                                            ? sRuntime.getWebExtensionController().disable(e, WebExtensionController.EnableSource.USER)
                                            : sRuntime.getWebExtensionController().enable(e, WebExtensionController.EnableSource.USER);
                                    gr.accept(v -> l.countDown(), er -> l.countDown());
                                }
                                return;
                            }
                        }
                    }
                    l.countDown();
                }, er -> l.countDown()));
                l.await(8, TimeUnit.SECONDS);
            }
        } catch (Exception ignored) {}
        return listExtensionsJson();
    }
}
