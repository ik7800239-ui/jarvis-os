package com.israil.jarvisos;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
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
        // Strictly lazy initialization on first Browser / browser_action call so chat startup uses ZERO Gecko CPU/RAM.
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
                    .userAgentOverride("Mozilla/5.0 (Android 14; Mobile; rv:130.0) Gecko/130.0 Firefox/130.0")
                    .build();
            visibleSession = createConfiguredSession(visSettings, true);
            visibleSession.open(sRuntime);
            geckoView.setSession(visibleSession);

            GeckoSessionSettings headSettings = new GeckoSessionSettings.Builder()
                    .usePrivateMode(false)
                    .allowJavascript(true)
                    .suspendMediaWhenInactive(false)
                    .userAgentOverride("Mozilla/5.0 (X11; Linux x86_64; rv:130.0) Gecko/20100101 Firefox/130.0")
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

    private static final String[] FLOW_COOKIE_DOMAINS = new String[]{
            "labs.google", "accounts.google.com", "google.com", "googleusercontent.com", "youtube.com"
    };

    private String captureScreenshotJson() {
        try {
            if (!ensureInitializedSync(8000)) {
                return "{\"ok\":false,\"error\":\"GeckoView engine not ready\"}";
            }
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<Bitmap> bmpRef = new AtomicReference<>();
            AtomicReference<String> errRef = new AtomicReference<>("");
            mainHandler.post(() -> {
                try {
                    GeckoResult<Bitmap> res = null;
                    if (isVisibleShown && geckoView != null && geckoView.getVisibility() == View.VISIBLE && visibleSession != null) {
                        res = geckoView.capturePixels();
                    } else if (headlessDisplay != null) {
                        res = headlessDisplay.capturePixels();
                    }
                    if (res == null) {
                        errRef.set("No active GeckoView surface to capture");
                        latch.countDown();
                        return;
                    }
                    res.accept(bmp -> {
                        bmpRef.set(bmp);
                        latch.countDown();
                    }, err -> {
                        errRef.set(err != null ? String.valueOf(err) : "capturePixels failed");
                        latch.countDown();
                    });
                } catch (Throwable t) {
                    errRef.set(String.valueOf(t.getMessage()));
                    latch.countDown();
                }
            });
            latch.await(5, TimeUnit.SECONDS);
            Bitmap bmp = bmpRef.get();
            if (bmp != null) {
                Bitmap scaled = bmp;
                int w = bmp.getWidth();
                int h = bmp.getHeight();
                if (w > 960 && h > 0) {
                    int nh = Math.max(1, (int) ((960.0 / w) * h));
                    scaled = Bitmap.createScaledBitmap(bmp, 960, nh, true);
                }
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                scaled.compress(Bitmap.CompressFormat.JPEG, 74, baos);
                int outW = scaled.getWidth();
                int outH = scaled.getHeight();
                if (scaled != bmp) scaled.recycle();
                bmp.recycle();
                String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                return new JSONObject()
                        .put("ok", true)
                        .put("mime", "image/jpeg")
                        .put("image_base64", b64)
                        .put("width", outW)
                        .put("height", outH)
                        .put("url", getCurrentUrl())
                        .put("note", "Screenshot captured; use vision or xy:x,y / ref clicks to interact.")
                        .toString();
            }
            // Fallback via WebExtension captureVisibleTab
            JSONObject extShot = callExtPort(new JSONObject().put("cmd", "screenshot"), 6000);
            if (extShot != null && extShot.optBoolean("ok", false) && !extShot.optString("image_base64", "").isEmpty()) {
                extShot.put("url", getCurrentUrl());
                return extShot.toString();
            }
            return new JSONObject()
                    .put("ok", false)
                    .put("error", errRef.get().isEmpty() ? "Screenshot unavailable on blank page" : errRef.get())
                    .toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"Screenshot failed: " + String.valueOf(t.getMessage()).replace("\"", "'") + "\"}";
        }
    }

    private JSONArray dumpGoogleFlowCookiesArray() throws Exception {
        JSONObject dump = callExtPort(new JSONObject().put("cmd", "get_cookies"), 8000);
        JSONArray all = dump != null ? dump.optJSONArray("cookies") : null;
        JSONArray out = new JSONArray();
        if (all == null) return out;
        String curHost = "";
        try {
            String cu = getCurrentUrl();
            if (cu != null && cu.startsWith("http")) curHost = Uri.parse(cu).getHost();
        } catch (Throwable ignored) {}
        for (int i = 0; i < all.length(); i++) {
            JSONObject c = all.optJSONObject(i);
            if (c == null) continue;
            String dom = c.optString("domain", "").toLowerCase(Locale.US);
            boolean keep = false;
            for (String fd : FLOW_COOKIE_DOMAINS) {
                if (dom.contains(fd)) { keep = true; break; }
            }
            if (!keep && curHost != null && !curHost.isEmpty()) {
                String cleanD = dom.startsWith(".") ? dom.substring(1) : dom;
                if (curHost.toLowerCase(Locale.US).endsWith(cleanD)) keep = true;
            }
            if (keep) out.put(c);
        }
        return out;
    }

    private void clearGoogleFlowSessionCookies(String extraUrl) {
        try {
            for (String fd : FLOW_COOKIE_DOMAINS) {
                try {
                    callExtPort(new JSONObject().put("cmd", "clear_cookies").put("domain", fd), 5000);
                } catch (Throwable ignored) {}
            }
            if (extraUrl != null && extraUrl.startsWith("http")) {
                String h = Uri.parse(extraUrl).getHost();
                if (h != null && !h.isEmpty()) {
                    callExtPort(new JSONObject().put("cmd", "clear_cookies").put("domain", h), 5000);
                }
            }
        } catch (Throwable ignored) {}
    }

    public String listBrowserProfilesJson() {
        try {
            JSONArray arr = new JSONArray(db.getSetting("browser_profiles_json", "[]"));
            String active = db.getSetting("browser_active_profile", "");
            return new JSONObject()
                    .put("ok", true)
                    .put("active_id", active)
                    .put("profiles", arr)
                    .toString();
        } catch (Throwable t) {
            return "{\"ok\":true,\"active_id\":\"\",\"profiles\":[]}";
        }
    }

    public JSONObject saveBrowserProfile(String profileName, String siteUrl) {
        JSONObject res = new JSONObject();
        try {
            ensureInitializedSync(8000);
            JSONArray cookies = dumpGoogleFlowCookiesArray();
            JSONArray arr = new JSONArray(db.getSetting("browser_profiles_json", "[]"));
            String rawName = profileName != null ? profileName.trim() : "";
            String pid = "";
            if (!rawName.isEmpty()) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it != null && (rawName.equalsIgnoreCase(it.optString("id")) || rawName.equalsIgnoreCase(it.optString("name")))) {
                        pid = it.optString("id");
                        rawName = it.optString("name");
                        break;
                    }
                }
            }
            if (rawName.isEmpty()) {
                rawName = "Flow Account #" + (arr.length() + 1);
            }
            if (pid.isEmpty()) {
                String slug = rawName.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "_").replaceAll("^_|_$", "");
                if (slug.isEmpty()) slug = "flow_" + (System.currentTimeMillis() / 1000L);
                pid = slug + "_" + (System.currentTimeMillis() % 10000L);
            }
            db.setSecret("browser_profile_cookies:" + pid, cookies.toString());
            String useUrl = (siteUrl != null && siteUrl.startsWith("http")) ? siteUrl : "https://labs.google/fx/tools/flow";
            JSONObject entry = new JSONObject()
                    .put("id", pid)
                    .put("name", rawName)
                    .put("site", useUrl)
                    .put("cookies_count", cookies.length())
                    .put("updated_at", System.currentTimeMillis() / 1000L);
            JSONArray next = new JSONArray();
            next.put(entry);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it != null && !pid.equals(it.optString("id"))) next.put(it);
            }
            db.setSetting("browser_profiles_json", next.toString());
            db.setSetting("browser_active_profile", pid);
            if (listener != null) listener.onSavedSitesChanged(db.getSetting("browser_saved_sites", "[]"));
            res.put("ok", true).put("active_id", pid).put("profile", entry).put("profiles", next);
        } catch (Throwable t) {
            try { res.put("ok", false).put("error", String.valueOf(t.getMessage())); } catch (Throwable ignored) {}
        }
        return res;
    }

    public JSONObject switchBrowserProfile(String profileIdOrName, String targetUrl) {
        JSONObject res = new JSONObject();
        try {
            ensureInitializedSync(8000);
            JSONArray arr = new JSONArray(db.getSetting("browser_profiles_json", "[]"));
            String q = profileIdOrName != null ? profileIdOrName.trim() : "";
            JSONObject found = null;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it != null && (q.equalsIgnoreCase(it.optString("id")) || q.equalsIgnoreCase(it.optString("name")))) {
                    found = it;
                    break;
                }
            }
            if (found == null) {
                return res.put("ok", false).put("error", "Profile not found: " + q);
            }
            String targetId = found.optString("id");
            String activeId = db.getSetting("browser_active_profile", "");
            // Auto-backup active profile cookies before swapping away
            if (!activeId.isEmpty() && !activeId.equals(targetId)) {
                try {
                    JSONArray curCks = dumpGoogleFlowCookiesArray();
                    if (curCks.length() > 0) db.setSecret("browser_profile_cookies:" + activeId, curCks.toString());
                } catch (Throwable ignored) {}
            }
            String savedRaw = db.getSecret("browser_profile_cookies:" + targetId);
            if (savedRaw == null || savedRaw.trim().isEmpty()) {
                return res.put("ok", false).put("error", "No cookies stored in profile " + found.optString("name"));
            }
            JSONArray targetCks = new JSONArray(savedRaw);
            String openUrl = (targetUrl != null && targetUrl.startsWith("http"))
                    ? targetUrl
                    : found.optString("site", "https://labs.google/fx/tools/flow");
            clearGoogleFlowSessionCookies(openUrl);
            callExtPort(new JSONObject().put("cmd", "set_cookies").put("url", openUrl).put("cookies", targetCks), 8000);
            db.setSetting("browser_active_profile", targetId);
            if (isVisibleShown && visibleSession != null) {
                mainHandler.post(() -> visibleSession.loadUri(openUrl));
            }
            if (headlessSession != null) {
                mainHandler.post(() -> headlessSession.loadUri(openUrl));
            }
            res.put("ok", true)
                    .put("active_id", targetId)
                    .put("profile", found)
                    .put("restored_cookies", targetCks.length())
                    .put("url", openUrl);
        } catch (Throwable t) {
            try { res.put("ok", false).put("error", String.valueOf(t.getMessage())); } catch (Throwable ignored) {}
        }
        return res;
    }

    public JSONObject startNewBrowserProfile(String newName, String targetUrl) {
        JSONObject res = new JSONObject();
        try {
            ensureInitializedSync(8000);
            JSONArray curCks = dumpGoogleFlowCookiesArray();
            String activeId = db.getSetting("browser_active_profile", "");
            if (curCks.length() > 0) {
                saveBrowserProfile(activeId.isEmpty() ? "" : activeId, targetUrl);
            }
            String openUrl = (targetUrl != null && targetUrl.startsWith("http"))
                    ? targetUrl
                    : "https://labs.google/fx/tools/flow";
            clearGoogleFlowSessionCookies(openUrl);
            db.setSetting("browser_active_profile", "");
            if (newName != null && !newName.trim().isEmpty()) {
                db.setSetting("browser_pending_profile_name", newName.trim());
            }
            mainHandler.post(() -> {
                if (visibleSession != null) visibleSession.loadUri(openUrl);
                if (headlessSession != null) headlessSession.loadUri(openUrl);
            });
            res.put("ok", true)
                    .put("cleared_active_session", true)
                    .put("login_url", openUrl)
                    .put("profiles", new JSONArray(db.getSetting("browser_profiles_json", "[]")));
        } catch (Throwable t) {
            try { res.put("ok", false).put("error", String.valueOf(t.getMessage())); } catch (Throwable ignored) {}
        }
        return res;
    }

    public JSONObject deleteBrowserProfile(String profileIdOrName) {
        JSONObject res = new JSONObject();
        try {
            JSONArray arr = new JSONArray(db.getSetting("browser_profiles_json", "[]"));
            String q = profileIdOrName != null ? profileIdOrName.trim() : "";
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                String id = it.optString("id");
                String nm = it.optString("name");
                if (q.equalsIgnoreCase(id) || q.equalsIgnoreCase(nm)) {
                    db.setSecret("browser_profile_cookies:" + id, "");
                    if (id.equals(db.getSetting("browser_active_profile", ""))) {
                        db.setSetting("browser_active_profile", "");
                    }
                    continue;
                }
                next.put(it);
            }
            db.setSetting("browser_profiles_json", next.toString());
            res.put("ok", true).put("profiles", next);
        } catch (Throwable t) {
            try { res.put("ok", false).put("error", String.valueOf(t.getMessage())); } catch (Throwable ignored) {}
        }
        return res;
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

            if ("screenshot".equals(op)) {
                return captureScreenshotJson();
            }
            if ("list_profiles".equals(op)) {
                return listBrowserProfilesJson();
            }
            if ("save_profile".equals(op)) {
                return saveBrowserProfile(text != null && !text.trim().isEmpty() ? text : ref, url).toString();
            }
            if ("switch_profile".equals(op)) {
                return switchBrowserProfile(text != null && !text.trim().isEmpty() ? text : ref, url).toString();
            }
            if ("new_profile".equals(op)) {
                return startNewBrowserProfile(text != null && !text.trim().isEmpty() ? text : ref, url).toString();
            }
            if ("delete_profile".equals(op)) {
                return deleteBrowserProfile(text != null && !text.trim().isEmpty() ? text : ref).toString();
            }
            if ("clear_cookies".equals(op)) {
                return clearSiteCookies(url != null && !url.isEmpty() ? url : text).toString();
            }
            if ("upload_file".equals(op) || "set_file_input".equals(op)) {
                String fPath = (text != null && !text.trim().isEmpty()) ? text.trim() : (url != null ? url.trim() : "");
                File f = new File(fPath);
                if (!f.isFile() || f.length() <= 0) {
                    return "{\"ok\":false,\"error\":\"File not found for browser upload: " + JSONObject.quote(fPath) + "\"}";
                }
                if (f.length() > 24_000_000L) {
                    return "{\"ok\":false,\"error\":\"File too large (>24MB) for browser upload hook\"}";
                }
                byte[] fBytes;
                try (FileInputStream fis = new FileInputStream(f)) {
                    fBytes = fis.readAllBytes();
                }
                String fnLow = f.getName().toLowerCase(Locale.US);
                String mime = fnLow.endsWith(".mp4") ? "video/mp4"
                        : (fnLow.endsWith(".webm") ? "video/webm"
                        : (fnLow.endsWith(".png") ? "image/png"
                        : (fnLow.endsWith(".jpg") || fnLow.endsWith(".jpeg") ? "image/jpeg" : "application/octet-stream")));
                String targetUrlUp = (url != null && url.startsWith("http")) ? url : (useVisible ? lastVisibleUrl : lastHeadlessUrl);
                JSONObject upCmd = new JSONObject()
                        .put("cmd", "dom_op")
                        .put("op", "upload_file")
                        .put("ref", ref == null ? "" : ref)
                        .put("file_name", f.getName())
                        .put("mime_type", mime)
                        .put("file_base64", Base64.encodeToString(fBytes, Base64.NO_WRAP))
                        .put("targetUrl", targetUrlUp == null ? "" : targetUrlUp);
                JSONObject upRes = callExtPort(upCmd, 25000);
                upRes.put("headless_mode", !useVisible);
                return upRes.toString();
            }

            String targetUrl = (url != null && url.startsWith("http")) ? url : (useVisible ? lastVisibleUrl : lastHeadlessUrl);
            JSONObject cmd = new JSONObject()
                    .put("cmd", "dom_op")
                    .put("op", op == null ? "snapshot" : op)
                    .put("ref", ref == null ? "" : ref)
                    .put("text", text == null ? "" : text)
                    .put("script", script == null ? "" : script)
                    .put("targetUrl", targetUrl == null ? "" : targetUrl);
            int domTimeoutMs = "colab_run".equals(op) ? 25000 : 15000;
            JSONObject res = callExtPort(cmd, domTimeoutMs);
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

    public static boolean hasCookieInVault(JarvisDbHelper db, String hostSubstr, String cookieName) {
        if (db == null || hostSubstr == null || hostSubstr.isEmpty()) return false;
        try {
            String raw = db.getSecret("gecko_cookies_vault");
            if (raw == null || raw.isEmpty()) return false;
            JSONObject obj = new JSONObject(raw);
            JSONArray keys = obj.names();
            if (keys == null) return false;
            for (int i = 0; i < keys.length(); i++) {
                String dom = keys.getString(i).toLowerCase(Locale.US);
                if (!dom.contains(hostSubstr.toLowerCase(Locale.US))) continue;
                String hdr = obj.optString(keys.getString(i), "");
                if (cookieName == null || cookieName.isEmpty()) {
                    if (!hdr.trim().isEmpty()) return true;
                } else if (hdr.contains(cookieName + "=")) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * Generates a video via Google Flow (labs.google/fx/tools/flow) using the built-in
     * headless GeckoView session & saved multi-account browser profiles.
     * Strictly stops without bypass if Google presents an interactive login or CAPTCHA gate.
     */
    public JSONObject generateGoogleFlowVideo(String prompt, int aspectMode, File outMp4File) {
        JSONObject out = new JSONObject();
        try {
            if (!ensureInitializedSync(9000)) {
                return out.put("ok", false).put("error", "GeckoView browser runtime not ready.");
            }
            JSONArray profiles = new JSONArray(db.getSetting("browser_profiles_json", "[]"));
            List<String> tryIds = new ArrayList<>();
            String activePid = db.getSetting("browser_active_profile", "").trim();
            tryIds.add(""); // try current live session first
            for (int i = 0; i < profiles.length(); i++) {
                JSONObject p = profiles.optJSONObject(i);
                if (p == null) continue;
                String pid = p.optString("id", "");
                String site = p.optString("site", "").toLowerCase(Locale.US);
                if (!pid.isEmpty() && !pid.equals(activePid) && (site.contains("labs.google") || site.contains("flow") || site.isEmpty())) {
                    tryIds.add(pid);
                }
            }

            String flowUrl = "https://labs.google/fx/tools/flow";
            for (String tryPid : tryIds) {
                if (!tryPid.isEmpty()) {
                    switchBrowserProfile(tryPid, flowUrl);
                    Thread.sleep(600);
                }
                JSONObject snap = new JSONObject(runBrowserAction("open", flowUrl, "headless", "", ""));
                Thread.sleep(1600);
                String gate = snap.optString("gate", "");
                if ("captcha_gate".equals(gate)) {
                    return out.put("ok", false).put("captcha_blocked", true)
                            .put("error", "Google Flow requested human CAPTCHA/verification — open Flow in Jarvis Browser to verify manually.");
                }
                if ("login_required".equals(gate)) {
                    continue;
                }

                // Locate prompt box and generate/create trigger on Flow page
                String findScript = "(function(){var ts=Array.from(document.querySelectorAll('textarea,[contenteditable=true],[role=textbox]'));"
                        + "var box=ts.find(function(e){var r=e.getBoundingClientRect();return r.width>80&&r.height>20;});"
                        + "if(!box)return {ok:false,reason:'no_prompt_box',txt:(document.body&&document.body.innerText||'').slice(0,500)};"
                        + "box.focus();return {ok:true,tag:box.tagName,cls:String(box.className||'')};})()";
                JSONObject foundBox = new JSONObject(runBrowserAction("eval", flowUrl, "headless", "", findScript));
                JSONObject boxRes = foundBox.optJSONObject("result");
                if (boxRes == null || !boxRes.optBoolean("ok", false)) {
                    String bTxt = boxRes != null ? boxRes.optString("txt", "").toLowerCase(Locale.US) : "";
                    if (bTxt.contains("sign in") || bTxt.contains("get started") || bTxt.contains("out of credits") || bTxt.contains("limit reached")) {
                        continue;
                    }
                }

                String safePrompt = prompt == null ? "cinematic futuristic scene" : prompt.replace("\n", " ").trim();
                String fillAndGoScript = "(function(p,isPortrait){"
                        + "var box=Array.from(document.querySelectorAll('textarea,[contenteditable=true],[role=textbox]')).find(function(e){var r=e.getBoundingClientRect();return r.width>80&&r.height>20;});"
                        + "if(!box)return {ok:false,error:'Prompt input missing on Google Flow'};"
                        + "box.focus();"
                        + "if(box.isContentEditable){box.textContent=p;}else{var d=Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value');if(d&&d.set)d.set.call(box,p);else box.value=p;}"
                        + "box.dispatchEvent(new Event('input',{bubbles:true}));box.dispatchEvent(new Event('change',{bubbles:true}));"
                        + "var btns=Array.from(document.querySelectorAll('button,[role=button]')).filter(function(b){"
                        + "var t=(b.innerText||b.getAttribute('aria-label')||'').toLowerCase();"
                        + "return !b.disabled&&(t.includes('generate')||t.includes('create')||t.includes('send')||t.includes('arrow_forward')||t.includes('submit'));});"
                        + "if(!btns.length)return {ok:false,error:'Generate button not active yet on Google Flow'};"
                        + "btns[btns.length-1].click();"
                        + "return {ok:true,clicked:String(btns[btns.length-1].innerText||btns[btns.length-1].getAttribute('aria-label')||'generate')};"
                        + "})(" + JSONObject.quote(safePrompt) + "," + (aspectMode == 0) + ")";

                JSONObject trig = new JSONObject(runBrowserAction("eval", flowUrl, "headless", "", fillAndGoScript));
                JSONObject trigRes = trig.optJSONObject("result");
                if (trigRes == null || !trigRes.optBoolean("ok", false)) {
                    continue;
                }

                // Poll generated <video> output up to 90s cleanly (never infinite loops)
                for (int poll = 0; poll < 30; poll++) {
                    Thread.sleep(3000);
                    String pollScript = "(function(){"
                            + "var body=(document.body&&document.body.innerText||'').toLowerCase();"
                            + "if(document.querySelector('iframe[src*=\"recaptcha\"],.g-recaptcha,#cf-turnstile'))return {gate:'captcha_gate'};"
                            + "if(body.includes('out of credits')||body.includes('quota exceeded'))return {quota:true};"
                            + "var vids=Array.from(document.querySelectorAll('video'));"
                            + "for(var i=0;i<vids.length;i++){var u=vids[i].currentSrc||vids[i].src||'';if(u&&(u.startsWith('http')||u.startsWith('blob:')))return {video_url:u};}"
                            + "return {pending:true};"
                            + "})()";
                    JSONObject pr = new JSONObject(runBrowserAction("eval", flowUrl, "headless", "", pollScript));
                    JSONObject pv = pr.optJSONObject("result");
                    if (pv == null) continue;
                    if ("captcha_gate".equals(pv.optString("gate"))) {
                        return out.put("ok", false).put("captcha_blocked", true)
                                .put("error", "Google Flow showed verification prompt during generation.");
                    }
                    if (pv.optBoolean("quota", false)) break;
                    String vidUrl = pv.optString("video_url", "").trim();
                    if (!vidUrl.isEmpty()) {
                        // Fetch bytes directly in page context so authenticated session/blob works cleanly
                        String b64Script = "fetch(" + JSONObject.quote(vidUrl) + ").then(function(r){return r.blob();}).then(function(b){"
                                + "return new Promise(function(res,rej){var rd=new FileReader();rd.onload=function(){res(String(rd.result||''));};rd.onerror=rej;rd.readAsDataURL(b);});"
                                + "})";
                        JSONObject dlRes = new JSONObject(runBrowserAction("eval", flowUrl, "headless", "", b64Script));
                        String dataUrl = dlRes.optString("result", "");
                        int comma = dataUrl.indexOf(',');
                        if (comma > 0) {
                            byte[] raw = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
                            if (raw != null && raw.length > 16384) {
                                try (FileOutputStream fos = new FileOutputStream(outMp4File)) {
                                    fos.write(raw);
                                }
                                dumpAndPersistCookiesForUrl(flowUrl);
                                return out.put("ok", true).put("path", outMp4File.getAbsolutePath()).put("bytes", raw.length);
                            }
                        }
                    }
                }
            }
            return out.put("ok", false).put("error", "Google Flow Web unavailable or not signed in (sign in via Studio -> Upload Providers -> Flow / Google).");
        } catch (Throwable t) {
            try { return out.put("ok", false).put("error", String.valueOf(t.getMessage())); }
            catch (Exception ignored) { return out; }
        }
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
