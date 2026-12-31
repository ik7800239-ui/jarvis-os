package com.israil.jarvisos;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SweepGradient;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.util.Base64;
import android.view.View;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Main Workspace Hosting AntiGem-Parity UI WebView + Built-In Self-Controlling Browser WebView.
 */
public class MainActivity extends Activity implements AgentNativeEngine.BrowserBridge {
    private WebView uiWeb;
    private GeckoBrowserEngine geckoBrowser;
    private FrameLayout rootFrame;
    private JarvisBootSplashView nativeBootSplash;
    private FrameLayout bannerContainer;
    private LevelPlayAdsManager adsManager;
    private static volatile java.lang.ref.WeakReference<MainActivity> activeUiRef = new java.lang.ref.WeakReference<>(null);
    private JarvisDbHelper db;
    private AgentNativeEngine engine;
    private JarvisPty ptyManager;
    private TextToSpeech tts;
    private SpeechRecognizer sr;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final JSONArray browserLogs = new JSONArray();
    private static final String DEFAULT_ANDROID_CLIENT_ID = "113060634580-1ch6d82315gqed4ao6qvggq3rn9kg15b.apps.googleusercontent.com";
    private static final String LEGACY_JARVIS_CLIENT_ID = "749411115243-87qnnv7pmknvdblomjq06otbam91ui9s.apps.googleusercontent.com";
    private static final String ANDROID_REDIRECT_URI = "com.israil.jarvisos:/oauth2redirect";
    private static final String LEGACY_REVDNS_REDIRECT_URI = "com.googleusercontent.apps.749411115243-87qnnv7pmknvdblomjq06otbam91ui9s:/oauth2redirect";
    private static final String LOOPBACK_REDIRECT_URI = "http://127.0.0.1:48123/oauth2callback";
    private static final String MCP_LOOPBACK_REDIRECT_URI = "http://127.0.0.1:48123/oauth/mcp-callback";
    private static final String GOOGLE_OAUTH_SCOPES = "openid https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/userinfo.profile https://www.googleapis.com/auth/youtube.upload https://www.googleapis.com/auth/youtube.readonly";
    private volatile String pendingAuthProvider = "google_oauth";
    private volatile String pendingPkceVerifier = "";
    private volatile String pendingPkceClientId = "";
    private volatile String pendingPkceState = "";
    private volatile String pendingPkceRedirectUri = LOOPBACK_REDIRECT_URI;
    private volatile String pendingPkceScope = "";
    private final ConcurrentHashMap<String, JSONObject> pendingMcpOAuthMap = new ConcurrentHashMap<>();
    private volatile JSONObject lastPendingMcpOAuth = null;
    private volatile String lastBrowserUrl = "";
    private volatile java.net.ServerSocket activeLoopbackSocket = null;
    private volatile java.net.ServerSocket activeBridgeSetupSocket = null;
    private volatile java.net.ServerSocket activeMediaSocket = null;
    private volatile int localMediaPort = 0;
    private final String localBrowserRpcToken = UUID.randomUUID().toString().replace("-", "");
    private View fullscreenCustomView = null;
    private WebChromeClient.CustomViewCallback fullscreenCallback = null;
    private FrameLayout fullscreenContainer = null;
    private static final String ACTION_JARVIS_AI_OAUTH_SYNC = "com.israil.jarvisos.ACTION_JARVIS_AI_OAUTH_SYNC";
    private static final int REQ_CAMERA = 301;
    private static final int REQ_PHOTO = 302;
    private static final int REQ_DOC = 303;
    private static final int REQ_VIDEO = 304;
    private static final int REQ_JARVIS_AI_AUTH = 305;
    private BroadcastReceiver companionOAuthReceiver = null;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try { WebView.enableSlowWholeDocumentDraw(); } catch (Throwable ignored) {}
        super.onCreate(savedInstanceState);
        activeUiRef = new java.lang.ref.WeakReference<>(this);
        JarvisRuntimeHost host = JarvisRuntimeHost.get(this);
        db = host.db;

        LinearLayout rootContainer = new LinearLayout(this);
        rootContainer.setOrientation(LinearLayout.VERTICAL);
        rootContainer.setBackgroundColor(Color.parseColor("#0B1020"));

        rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(Color.parseColor("#0B1020"));

        // Real Mozilla GeckoView 130 Built-In + Offscreen Headless Browser (WebExtensions + Persistent Profile + Google Login)
        geckoBrowser = new GeckoBrowserEngine(this, db, mainHandler, new GeckoBrowserEngine.Listener() {
            @Override
            public void onUrlChanged(String url) {
                if (url != null && url.startsWith("http")) lastBrowserUrl = url;
                if (uiWeb != null) {
                    uiWeb.post(() -> uiWeb.evaluateJavascript("window.onBrowserUrlChange && window.onBrowserUrlChange(" + JSONObject.quote(url) + ");", null));
                }
            }

            @Override
            public void onConsoleLog(String line) {
                if (line != null && !line.trim().isEmpty()) {
                    synchronized (browserLogs) {
                        if (browserLogs.length() > 80) browserLogs.remove(0);
                        browserLogs.put(line);
                    }
                }
            }

            @Override
            public void onSavedSitesChanged(String domainsJson) {
                // Persisted automatically in db.setSetting("browser_saved_sites", ...)
            }
        });

        // Main AntiGem-Style Full Workspace UI WebView
        uiWeb = new WebView(this);
        WebSettings us = uiWeb.getSettings();
        us.setJavaScriptEnabled(true);
        us.setDomStorageEnabled(true);
        us.setAllowFileAccess(true);
        us.setAllowFileAccessFromFileURLs(true);
        us.setAllowUniversalAccessFromFileURLs(true);
        us.setAllowContentAccess(true);
        us.setMediaPlaybackRequiresUserGesture(false);
        uiWeb.setBackgroundColor(Color.parseColor("#0B1020"));

        JarvisRuntimeHost rHost = JarvisRuntimeHost.get(this);
        rHost.attachBrowserBridge(this);
        engine = rHost.engine;
        ptyManager = rHost.ptyManager;
        JarvisHotGate.setUiHostCallback(new JarvisHotGate.UiHostCallback() {
            @Override
            public void reloadUi(boolean forceFactory) {
                if (uiWeb != null) {
                    uiWeb.loadUrl(forceFactory ? "file:///android_asset/ui/index.html?safe=1" : JarvisHotGate.resolveInitialUiUrl(MainActivity.this, db));
                }
            }

            @Override
            public void openMiniApp(String slug, String url) {
                if (geckoBrowser != null && url != null && !url.isEmpty()) {
                    geckoBrowser.showVisibleBrowser(true, url);
                }
            }
        });
        uiWeb.addJavascriptInterface(new JsBridge(), "JarvisBridge");
        uiWeb.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                Uri u = request != null ? request.getUrl() : null;
                if (u != null) {
                    String us = u.toString();
                    if (us.startsWith("http://") || us.startsWith("https://")) {
                        launchExternalBrowserUrl(us);
                        return true;
                    }
                }
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                JarvisHotGate.injectExtensionsIntoWebView(MainActivity.this, db, view, url);
                dismissNativeBootSplash();
            }
        });
        uiWeb.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                mainHandler.post(() -> {
                    if (fullscreenCustomView != null) {
                        if (fullscreenCallback != null) fullscreenCallback.onCustomViewHidden();
                        return;
                    }
                    fullscreenCustomView = view;
                    fullscreenCallback = callback;
                    if (fullscreenContainer == null) {
                        fullscreenContainer = new FrameLayout(MainActivity.this);
                        fullscreenContainer.setBackgroundColor(Color.BLACK);
                        rootFrame.addView(fullscreenContainer, new FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
                    }
                    fullscreenContainer.removeAllViews();
                    fullscreenContainer.addView(view, new FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
                    fullscreenContainer.setVisibility(View.VISIBLE);
                    uiWeb.setVisibility(View.GONE);
                });
            }

            @Override
            public void onHideCustomView() {
                mainHandler.post(() -> {
                    if (fullscreenCustomView == null) return;
                    uiWeb.setVisibility(View.VISIBLE);
                    if (fullscreenContainer != null) {
                        fullscreenContainer.removeAllViews();
                        fullscreenContainer.setVisibility(View.GONE);
                    }
                    fullscreenCustomView = null;
                    if (fullscreenCallback != null) {
                        try { fullscreenCallback.onCustomViewHidden(); } catch (Exception ignored) {}
                        fullscreenCallback = null;
                    }
                });
            }
        });
        startLocalMediaServer();

        rootFrame.addView(uiWeb, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        bp.topMargin = (int) (116 * getResources().getDisplayMetrics().density);
        bp.bottomMargin = (int) (10 * getResources().getDisplayMetrics().density);
        rootFrame.addView(geckoBrowser.getView(), bp);
        nativeBootSplash = new JarvisBootSplashView(this);
        rootFrame.addView(nativeBootSplash, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        mainHandler.postDelayed(this::dismissNativeBootSplash, 1400);

        rootContainer.addView(rootFrame, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        bannerContainer = new FrameLayout(this);
        bannerContainer.setBackgroundColor(Color.parseColor("#0B1020"));
        bannerContainer.setVisibility(View.INVISIBLE);
        rootContainer.addView(bannerContainer, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1));

        setContentView(rootContainer);

        adsManager = new LevelPlayAdsManager(this, db);
        adsManager.setStatusListener(() -> {
            if (adsManager != null && uiWeb != null) {
                uiWeb.post(() -> uiWeb.evaluateJavascript(
                        "window.onAdsStatusUpdated && window.onAdsStatusUpdated(" + adsManager.getStatusJson().toString() + ");", null));
            }
        });
        adsManager.init(bannerContainer);

        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                com.israil.jarvisos.media.VoiceSynthEngine.selectBestNaturalTtsVoice(tts, new Locale("hi", "IN"));
                tts.setSpeechRate(1.04f);
            }
        });

        requestRuntimePermissions();
        host.syncForegroundPolicy("Ready");
        registerAndroidBackHandler();
        JarvisDailyReceiver.rescheduleDailyAlarm(this, db);
        syncLegacyAliasComponent();
        companionOAuthReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                triggerCompanionGoogleSync(false);
            }
        };
        try {
            IntentFilter f = new IntentFilter(ACTION_JARVIS_AI_OAUTH_SYNC);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(companionOAuthReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(companionOAuthReceiver, f);
            }
        } catch (Exception ignored) {}
        uiWeb.loadUrl(JarvisHotGate.resolveInitialUiUrl(this, db));
        handleAuthIntent(getIntent());
        handleSharedChatIntent(getIntent());
        handleCoderTaskIntent(getIntent());
        handleCompanionSyncIntent(getIntent());
        new Thread(() -> {
            engine.ensureBuiltInEnv();
            // Keep app launch instant (<1s CPU/RAM lightweight like AntiGem): no eager catalog decompress, vault scan, or external Termux wake.
        }, "jarvis-env-init").start();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAuthIntent(intent);
        handleSharedChatIntent(intent);
        handleCoderTaskIntent(intent);
        handleCompanionSyncIntent(intent);
    }

    private void dismissNativeBootSplash() {
        final JarvisBootSplashView sp = nativeBootSplash;
        if (sp == null || sp.dismissed) return;
        sp.dismissed = true;
        mainHandler.post(() -> {
            try {
                sp.animate().alpha(0f).scaleX(1.06f).scaleY(1.06f).setDuration(320).withEndAction(() -> {
                    sp.running = false;
                    try { if (sp.getParent() != null) rootFrame.removeView(sp); } catch (Exception ignored) {}
                    nativeBootSplash = null;
                }).start();
            } catch (Exception ignored) {
                sp.running = false;
                try { if (sp.getParent() != null) rootFrame.removeView(sp); } catch (Exception ignored2) {}
                nativeBootSplash = null;
            }
        });
    }

    private static final class JarvisBootSplashView extends View {
        volatile boolean running = true;
        volatile boolean dismissed = false;
        private final Paint pBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pRing = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private final long startMs = System.currentTimeMillis();

        JarvisBootSplashView(Context c) {
            super(c);
            pBg.setColor(Color.parseColor("#040814"));
            pRing.setStyle(Paint.Style.STROKE);
            pRing.setStrokeCap(Paint.Cap.ROUND);
            pTxt.setColor(Color.parseColor("#E0F2FE"));
            pTxt.setTextAlign(Paint.Align.CENTER);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            running = true;
            postInvalidateOnAnimation();
        }

        @Override
        protected void onDetachedFromWindow() {
            running = false;
            super.onDetachedFromWindow();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) return;
            canvas.drawRect(0, 0, w, h, pBg);
            float cx = w * 0.5f;
            float cy = h * 0.45f;
            float d = getResources().getDisplayMetrics().density;
            float sec = (System.currentTimeMillis() - startMs) / 1000f;
            float ang = (sec * 165f) % 360f;
            float r1 = 58f * d;
            float r2 = 42f * d;

            pGlow.setStyle(Paint.Style.FILL);
            pGlow.setColor(Color.argb((int) (42 + 24 * Math.sin(sec * 5.0)), 34, 211, 238));
            canvas.drawCircle(cx, cy, r1 * 1.18f, pGlow);

            pRing.setStrokeWidth(3.2f * d);
            pRing.setShader(new SweepGradient(cx, cy, new int[]{Color.TRANSPARENT, Color.parseColor("#22D3EE"), Color.parseColor("#818CF8")}, null));
            canvas.save();
            canvas.rotate(ang, cx, cy);
            oval.set(cx - r1, cy - r1, cx + r1, cy + r1);
            canvas.drawArc(oval, 0, 250, false, pRing);
            canvas.restore();

            pRing.setShader(null);
            pRing.setStrokeWidth(2.4f * d);
            pRing.setColor(Color.parseColor("#818CF8"));
            canvas.save();
            canvas.rotate(-ang * 1.35f, cx, cy);
            oval.set(cx - r2, cy - r2, cx + r2, cy + r2);
            canvas.drawArc(oval, 25, 190, false, pRing);
            canvas.restore();

            pGlow.setColor(Color.parseColor("#22D3EE"));
            canvas.drawCircle(cx, cy, 8f * d + 2f * d * (float) Math.sin(sec * 6.5), pGlow);
            pTxt.setTextSize(17f * d);
            pTxt.setFakeBoldText(true);
            canvas.drawText("JARVIS OS", cx, cy + r1 + 36f * d, pTxt);

            if (running && !dismissed) {
                postInvalidateOnAnimation();
            }
        }
    }

    private void syncLegacyAliasComponent() {
        try {
            boolean companionInstalled = engine != null && engine.isPackageInstalled("com.example.jarvis");
            getPackageManager().setComponentEnabledSetting(
                    new ComponentName(this, "com.israil.jarvisos.LegacyJarvisRedirectAlias"),
                    companionInstalled ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED : PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
        } catch (Exception ignored) {}
    }

    private void handleCompanionSyncIntent(Intent intent) {
        if (intent != null && ACTION_JARVIS_AI_OAUTH_SYNC.equals(intent.getAction())) {
            triggerCompanionGoogleSync(true);
        }
    }

    private void triggerCompanionGoogleSync(boolean showToast) {
        new Thread(() -> {
            JSONObject comp = engine.syncGoogleFromCompanionApp();
            JSONObject rep = engine.syncLocalDeviceVault(true);
            boolean synced = comp.optBoolean("synced", false) || rep.optBoolean("companion_google_synced", false);
            String label = comp.optString("email", comp.optString("channel_name", "Google + YouTube Connected"));
            mainHandler.post(() -> {
                if (showToast && synced) {
                    Toast.makeText(MainActivity.this, "Connected via JARVIS AI: " + label, Toast.LENGTH_LONG).show();
                }
                if (uiWeb != null) {
                    uiWeb.evaluateJavascript("window.onDeviceVaultSynced && window.onDeviceVaultSynced(" + rep.toString() + ", " + (!showToast) + ");", null);
                    if (synced) {
                        uiWeb.evaluateJavascript("window.onExternalAuthCompleted && window.onExternalAuthCompleted('google_oauth', true, " + JSONObject.quote(label) + ");", null);
                        uiWeb.evaluateJavascript("window.onSocialStateUpdated && window.onSocialStateUpdated();", null);
                    }
                }
            });
        }, "jarvis-companion-sync").start();
    }

    private void handleCoderTaskIntent(Intent intent) {
        if (intent == null || !JarvisCoderReceiver.ACTION_RUN_CODER_TASK.equals(intent.getAction())) return;
        final String tid = intent.getStringExtra("thread_id");
        final String prompt = intent.getStringExtra("prompt");
        if (tid != null && !tid.isEmpty()) {
            mainHandler.postDelayed(() -> {
                if (uiWeb != null) {
                    uiWeb.evaluateJavascript("window.onExternalCoderThreadUpdated && window.onExternalCoderThreadUpdated("
                            + JSONObject.quote(tid) + "," + JSONObject.quote(prompt == null ? "" : prompt) + ");", null);
                }
            }, 450);
        }
    }

    public static void notifyExternalCoderThreadUpdate(final String threadId) {
        MainActivity act = activeUiRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed() || act.uiWeb == null) return;
        act.mainHandler.post(() -> act.uiWeb.evaluateJavascript(
                "window.onExternalCoderThreadUpdated && window.onExternalCoderThreadUpdated(" + JSONObject.quote(threadId == null ? "" : threadId) + ");", null));
    }

    public static void dispatchLiveEventToUi(final String threadId, final JSONObject ev) {
        MainActivity act = activeUiRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed() || act.uiWeb == null || ev == null) return;
        final String evStr = ev.toString();
        act.mainHandler.post(() -> act.uiWeb.evaluateJavascript(
                "window.onAgentLiveEvent && window.onAgentLiveEvent(" + evStr + ");", null));
    }

    public static void dispatchTurnDoneToUi(final JSONObject msg) {
        MainActivity act = activeUiRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed() || act.uiWeb == null || msg == null) return;
        final String msgStr = msg.toString();
        act.mainHandler.post(() -> act.uiWeb.evaluateJavascript(
                "window.onAgentTurnDone && window.onAgentTurnDone(" + msgStr + ");", null));
    }

    public static void dispatchTurnErrorToUi(final String err) {
        MainActivity act = activeUiRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed() || act.uiWeb == null) return;
        String errJson;
        try { errJson = new JSONObject().put("error", err == null ? "Failed" : err).toString(); } catch (Exception ignored) { errJson = "{\"error\":\"Failed\"}"; }
        final String finalErr = errJson;
        act.mainHandler.post(() -> act.uiWeb.evaluateJavascript(
                "window.onAgentTurnError && window.onAgentTurnError(" + finalErr + ");", null));
    }

    public static void dispatchSocialUpdatedToUi() {
        MainActivity act = activeUiRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed() || act.uiWeb == null) return;
        act.mainHandler.post(() -> act.uiWeb.evaluateJavascript(
                "window.onSocialStateUpdated && window.onSocialStateUpdated();", null));
    }

    public static void dispatchCompanionMcpUpdatedToUi() {
        MainActivity act = activeUiRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed() || act.uiWeb == null) return;
        act.mainHandler.post(() -> act.uiWeb.evaluateJavascript(
                "window.onCompanionMcpUpdated && window.onCompanionMcpUpdated();", null));
    }

    private void registerAndroidBackHandler() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        this::handleAndroidBackNavigation
                );
            } catch (Throwable ignored) {}
        }
    }

    private void handleAndroidBackNavigation() {
        if (uiWeb == null) {
            moveTaskToBack(true);
            return;
        }
        mainHandler.post(() -> {
            if (geckoBrowser != null && geckoBrowser.canVisibleGoBack()) {
                geckoBrowser.goVisibleBack();
                return;
            }
            uiWeb.evaluateJavascript("(function(){try{return window.handleAndroidBack ? (window.handleAndroidBack() ? 'handled' : 'root') : 'root';}catch(e){return 'root';}})()", val -> {
                if (val == null || val.contains("root")) {
                    moveTaskToBack(true);
                }
            });
        });
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        handleAndroidBackNavigation();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 102 && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            try {
                startActivityForResult(new Intent(MediaStore.ACTION_IMAGE_CAPTURE), REQ_CAMERA);
            } catch (Exception ignored) {}
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        new Thread(() -> {
            try {
                File dir = new File(getFilesDir(), "attachments");
                if (!dir.exists()) dir.mkdirs();
                if (requestCode == REQ_CAMERA && data.getExtras() != null && data.getExtras().get("data") instanceof Bitmap) {
                    Bitmap bmp = (Bitmap) data.getExtras().get("data");
                    File out = new File(dir, "cam_" + System.currentTimeMillis() + ".jpg");
                    String b64 = compressBitmapToJpeg(bmp, out);
                    JSONObject att = new JSONObject().put("ok", true).put("kind", "image")
                            .put("name", out.getName()).put("path", out.getAbsolutePath())
                            .put("size", out.length()).put("base64", b64);
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onChatAttachmentAdded && window.onChatAttachmentAdded(" + att.toString() + ");", null));
                } else if (requestCode == REQ_PHOTO && data.getData() != null) {
                    Uri uri = data.getData();
                    Bitmap bmp;
                    try (InputStream is = getContentResolver().openInputStream(uri)) {
                        bmp = BitmapFactory.decodeStream(is);
                    }
                    if (bmp != null) {
                        File out = new File(dir, "img_" + System.currentTimeMillis() + ".jpg");
                        String b64 = compressBitmapToJpeg(bmp, out);
                        JSONObject att = new JSONObject().put("ok", true).put("kind", "image")
                                .put("name", queryDisplayName(uri, out.getName())).put("path", out.getAbsolutePath())
                                .put("size", out.length()).put("base64", b64);
                        mainHandler.post(() -> uiWeb.evaluateJavascript("window.onChatAttachmentAdded && window.onChatAttachmentAdded(" + att.toString() + ");", null));
                    }
                } else if (requestCode == REQ_DOC && data.getData() != null) {
                    Uri uri = data.getData();
                    String fname = queryDisplayName(uri, "doc_" + System.currentTimeMillis() + ".bin").replaceAll("[^a-zA-Z0-9._-]", "_");
                    String mime = getContentResolver().getType(uri);
                    if (mime == null || mime.isEmpty()) mime = "application/octet-stream";
                    File out = new File(dir, fname);
                    try (InputStream is = getContentResolver().openInputStream(uri);
                         FileOutputStream fos = new FileOutputStream(out)) {
                        byte[] buf = new byte[8192];
                        int n;
                        long total = 0;
                        while (is != null && (n = is.read(buf)) > 0 && total < 80_000_000L) {
                            fos.write(buf, 0, n);
                            total += n;
                        }
                    }
                    String inlineB64 = "";
                    if (out.length() <= 6_000_000L && (mime.startsWith("audio/") || mime.equals("application/pdf") || mime.startsWith("image/"))) {
                        try (java.io.FileInputStream fis = new java.io.FileInputStream(out)) {
                            byte[] rawB = fis.readAllBytes();
                            inlineB64 = Base64.encodeToString(rawB, Base64.NO_WRAP);
                        } catch (Exception ignored) {}
                    }
                    JSONObject att = new JSONObject().put("ok", true).put("kind", mime.startsWith("video/") ? "video" : "file")
                            .put("name", fname).put("path", out.getAbsolutePath())
                            .put("size", out.length()).put("mime", mime).put("base64", inlineB64);
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onChatAttachmentAdded && window.onChatAttachmentAdded(" + att.toString() + ");", null));
                } else if (requestCode == REQ_VIDEO && data.getData() != null) {
                    Uri uri = data.getData();
                    String fname = queryDisplayName(uri, "vid_" + System.currentTimeMillis() + ".mp4").replaceAll("[^a-zA-Z0-9._-]", "_");
                    String mime = getContentResolver().getType(uri);
                    if (mime == null || !mime.startsWith("video/")) mime = "video/mp4";
                    File out = new File(dir, fname);
                    try (InputStream is = getContentResolver().openInputStream(uri);
                         FileOutputStream fos = new FileOutputStream(out)) {
                        byte[] buf = new byte[8192];
                        int n;
                        long total = 0;
                        while (is != null && (n = is.read(buf)) > 0 && total < 80_000_000L) {
                            fos.write(buf, 0, n);
                            total += n;
                        }
                    }
                    String vidB64 = "";
                    if (out.length() <= 6_500_000L) {
                        try (java.io.FileInputStream fis = new java.io.FileInputStream(out)) {
                            byte[] rawB = fis.readAllBytes();
                            vidB64 = Base64.encodeToString(rawB, Base64.NO_WRAP);
                        } catch (Exception ignored) {}
                    }
                    // Also capture keyframes & duration into MediaLinkAnalyzer + inline frames_b64 for multimodal LLM analysis
                    JSONArray framesB64 = new JSONArray();
                    try {
                        com.israil.jarvisos.media.MediaLinkAnalyzer.PendingAttachment pa =
                                new com.israil.jarvisos.media.MediaLinkAnalyzer.PendingAttachment();
                        pa.name = fname;
                        pa.kind = "video";
                        pa.mime = mime;
                        pa.localPath = out.getAbsolutePath();
                        pa.sizeBytes = out.length();
                        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                        try {
                            mmr.setDataSource(out.getAbsolutePath());
                            String dStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                            String wStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                            String hStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                            if (dStr != null) pa.durationMs = Math.max(1000L, Long.parseLong(dStr));
                            if (wStr != null) pa.width = Integer.parseInt(wStr);
                            if (hStr != null) pa.height = Integer.parseInt(hStr);
                        } finally {
                            try { mmr.release(); } catch (Exception ignored) {}
                        }
                        pa.frames = com.israil.jarvisos.media.MediaLinkAnalyzer.sampleFramesFromVideoPath(out.getAbsolutePath(), 6);
                        com.israil.jarvisos.media.MediaLinkAnalyzer.setPendingAttachment(pa);
                        if (pa.frames != null) {
                            for (int fi = 0; fi < Math.min(4, pa.frames.size()); fi++) {
                                byte[] fb = pa.frames.get(fi);
                                if (fb != null && fb.length > 0) framesB64.put(Base64.encodeToString(fb, Base64.NO_WRAP));
                            }
                        }
                    } catch (Exception ignored) {}
                    String contentUri = com.israil.jarvisos.media.JarvisMediaProvider.uriForAttachment(out.getName()).toString();
                    JSONObject att = new JSONObject().put("ok", true).put("kind", "video")
                            .put("name", fname).put("path", out.getAbsolutePath())
                            .put("content_uri", contentUri)
                            .put("size", out.length()).put("mime", mime).put("base64", vidB64)
                            .put("frames_b64", framesB64);
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onChatAttachmentAdded && window.onChatAttachmentAdded(" + att.toString() + ");", null));
                }
            } catch (Exception ex) {
                mainHandler.post(() -> Toast.makeText(MainActivity.this, "Attach failed: " + ex.getMessage(), Toast.LENGTH_SHORT).show());
            }
        }).start();
    }

    private String compressBitmapToJpeg(Bitmap src, File outFile) throws Exception {
        int w = src.getWidth(), h = src.getHeight();
        int maxDim = 1280;
        Bitmap scaled = src;
        if (w > maxDim || h > maxDim) {
            float sc = Math.min((float) maxDim / w, (float) maxDim / h);
            scaled = Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * sc)), Math.max(1, Math.round(h * sc)), true);
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos);
        byte[] bytes = baos.toByteArray();
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            fos.write(bytes);
        }
        return Base64.encodeToString(bytes, Base64.NO_WRAP);
    }

    private String queryDisplayName(Uri uri, String fallback) {
        try (android.database.Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex("_display_name");
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && !n.trim().isEmpty()) return n;
                }
            }
        } catch (Exception ignored) {}
        return fallback;
    }

    private void handleAuthIntent(Intent intent) {
        if (intent == null || intent.getData() == null) return;
        Uri data = intent.getData();
        String scheme = data.getScheme();
        boolean isCustomAppScheme = scheme != null && (
                "jarvisos".equalsIgnoreCase(scheme)
                || "com.israil.jarvisos".equalsIgnoreCase(scheme)
                || "com.example.jarvis".equalsIgnoreCase(scheme)
                || scheme.toLowerCase(Locale.US).startsWith("com.googleusercontent.apps."));
        if (!isCustomAppScheme) return;
        String err = data.getQueryParameter("error");
        String prov = data.getQueryParameter("provider");
        if (prov == null || prov.isEmpty()) prov = pendingAuthProvider;
        if (err != null && !err.isEmpty()) {
            final String fProv = prov;
            final String fErr = err;
            mainHandler.post(() -> {
                Toast.makeText(MainActivity.this, "Sign-In failed: " + fErr, Toast.LENGTH_LONG).show();
                if (uiWeb != null) {
                    uiWeb.evaluateJavascript("window.onExternalAuthCompleted && window.onExternalAuthCompleted("
                            + JSONObject.quote(fProv) + ", false, " + JSONObject.quote(fErr) + ");", null);
                }
            });
            return;
        }
        String token = data.getQueryParameter("access_token");
        String code = data.getQueryParameter("code");
        String username = data.getQueryParameter("username");
        if (username != null && !username.isEmpty()) {
            db.setSetting("account_username", username);
        }
        if (token != null && !token.isEmpty()) {
            db.setSecret("oauth_token:" + prov, token);
            db.setSecret("mcp_token:" + prov, token);
            db.ensureCatalogProviderInDb(prov);
            final String fProv = prov;
            mainHandler.post(() -> uiWeb.evaluateJavascript(
                    "window.onExternalAuthCompleted && window.onExternalAuthCompleted(" + JSONObject.quote(fProv) + ", true, 'Signed in');", null));
        } else if (code != null && !code.isEmpty()) {
            db.setSecret("oauth_code:" + prov, code);
            db.ensureCatalogProviderInDb(prov);
            if ("google_oauth".equals(prov) || "com.example.jarvis".equalsIgnoreCase(scheme) || "com.israil.jarvisos".equalsIgnoreCase(scheme) || (scheme != null && scheme.toLowerCase(Locale.US).startsWith("com.googleusercontent.apps."))) {
                String cid = !pendingPkceClientId.isEmpty() ? pendingPkceClientId
                        : db.getSetting("pending_pkce_cid", LEGACY_JARVIS_CLIENT_ID);
                String ver = !pendingPkceVerifier.isEmpty() ? pendingPkceVerifier : db.getSetting("pending_pkce_verifier", "");
                String redir;
                if (scheme != null && scheme.toLowerCase(Locale.US).startsWith("com.googleusercontent.apps.")) {
                    redir = (!pendingPkceRedirectUri.isEmpty() && pendingPkceRedirectUri.startsWith("com.googleusercontent.apps."))
                            ? pendingPkceRedirectUri : (scheme + ":/oauth2redirect");
                } else if ("com.example.jarvis".equalsIgnoreCase(scheme) || "com.israil.jarvisos".equalsIgnoreCase(scheme)) {
                    redir = (!pendingPkceRedirectUri.isEmpty() && !pendingPkceRedirectUri.startsWith("http"))
                            ? pendingPkceRedirectUri : (scheme + ":/oauth2redirect");
                } else {
                    redir = !pendingPkceRedirectUri.isEmpty() ? pendingPkceRedirectUri : db.getSetting("pending_pkce_redirect", LEGACY_REVDNS_REDIRECT_URI);
                }
                handleGoogleAuthCodeAsync("google_oauth", code, cid, ver, redir);
                return;
            }
            final String fProv = prov;
            mainHandler.post(() -> uiWeb.evaluateJavascript(
                    "window.onExternalAuthCompleted && window.onExternalAuthCompleted(" + JSONObject.quote(fProv) + ", true, 'Code saved');", null));
        }
    }

    private void handleSharedChatIntent(Intent intent) {
        if (intent == null) return;
        Uri data = intent.getData();
        if (data == null && Intent.ACTION_SEND.equals(intent.getAction())) {
            try {
                Object extraStream = intent.getExtras() != null ? intent.getExtras().get(Intent.EXTRA_STREAM) : null;
                if (extraStream instanceof Uri) data = (Uri) extraStream;
            } catch (Exception ignored) {}
        }
        if (data == null) return;
        final Uri uri = data;
        final String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.US) : "";
        final String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.US) : "";

        boolean isDeepChat = "jarvisos".equals(scheme) && "chat".equals(host);
        boolean isJsonFile = "content".equals(scheme) || "file".equals(scheme);
        if (!isDeepChat && !isJsonFile) return;

        new Thread(() -> {
            try {
                String rawJson = null;
                if (isDeepChat) {
                    String encoded = uri.getQueryParameter("d");
                    if (encoded != null && !encoded.isEmpty()) {
                        byte[] decoded;
                        try {
                            decoded = Base64.decode(encoded, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
                        } catch (IllegalArgumentException e) {
                            decoded = Base64.decode(encoded, Base64.DEFAULT);
                        }
                        rawJson = new String(decoded, StandardCharsets.UTF_8);
                    }
                } else {
                    String type = getContentResolver().getType(uri);
                    String tail = uri.toString().toLowerCase(Locale.US);
                    if ((type == null || !type.contains("json")) && !tail.contains(".json") && !tail.contains("jarvischat")) {
                        return;
                    }
                    try (InputStream is = getContentResolver().openInputStream(uri)) {
                        if (is == null) return;
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int r, tot = 0;
                        while ((r = is.read(buf)) != -1) {
                            tot += r;
                            if (tot > 2_500_000) return;
                            bos.write(buf, 0, r);
                        }
                        rawJson = bos.toString(StandardCharsets.UTF_8.name());
                    }
                }
                if (rawJson == null || !rawJson.trim().startsWith("{")) return;
                JSONObject pkg = new JSONObject(rawJson);
                if (!pkg.has("thread") || !pkg.has("messages")) return;
                pkg.put("ok", true);
                JSONObject res = db.upsertImportedThreadAndMessages(pkg);
                if (res.optBoolean("ok", false)) {
                    final String tid = res.optString("thread_id", "");
                    final String title = res.optString("title", "Shared Chat");
                    mainHandler.postDelayed(() -> {
                        Toast.makeText(MainActivity.this, "Opened shared chat: " + title, Toast.LENGTH_SHORT).show();
                        if (uiWeb != null) {
                            uiWeb.evaluateJavascript(
                                    "window.onSharedChatOpened && window.onSharedChatOpened(" + JSONObject.quote(tid) + "," + JSONObject.quote(title) + ");", null);
                        }
                    }, 450);
                }
            } catch (Exception ignored) {}
        }, "jarvis-share-import").start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (adsManager != null) adsManager.resumeBanner();
        syncLegacyAliasComponent();
        JarvisRuntimeHost.get(this).syncForegroundPolicy("Ready");
        if (uiWeb != null) {
            final String runtimeSnap = JarvisRuntimeHost.get(this).getRuntimeSnapshotJson().toString();
            uiWeb.post(() -> {
                uiWeb.evaluateJavascript(
                        "window.onNativeStateRefresh && window.onNativeStateRefresh(" + getPermissionsJsonString() + ");", null);
                uiWeb.evaluateJavascript(
                        "window.onNativeResumedSync && window.onNativeResumedSync(" + runtimeSnap + ");", null);
            });
        }
        // Only touch external bridge/Antigravity on resume if explicitly active; avoids heavy CPU & Termux wakeups during chat.
        if ("antigravity".equals(db.getSetting("active_provider", ""))
                || "1".equals(db.getSetting("auto_wake_termux", "0"))) {
            new Thread(() -> {
                try {
                    engine.stageBridgeAssetToDownloads();
                    final String agyJson = engine.getAgyStatusJson(false);
                    if (uiWeb != null) {
                        mainHandler.post(() -> uiWeb.evaluateJavascript("window.onAgyStatus && window.onAgyStatus(" + agyJson + ");", null));
                    }
                } catch (Exception ignored) {}
            }, "jarvis-resume-agy").start();
        }
    }

    private boolean isIgnoringBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) {
            return true;
        }
    }

    private String getPermissionsJsonString() {
        try {
            boolean allFiles = engine != null && engine.isAllFilesGranted();
            boolean mic = Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            boolean cam = Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
            boolean mediaGranted = Build.VERSION.SDK_INT >= 33
                    ? (checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED)
                    : (Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED);
            return new JSONObject()
                    .put("all_files_granted", allFiles)
                    .put("media_granted", mediaGranted)
                    .put("overlay_granted", Settings.canDrawOverlays(this))
                    .put("accessibility_enabled", JarvisOSAccessibilityService.instance != null)
                    .put("battery_ignored", isIgnoringBatteryOptimizations())
                    .put("mic_granted", mic)
                    .put("camera_granted", cam)
                    .toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private void requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT >= 23) {
            ArrayList<String> req = new ArrayList<>();
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.RECORD_AUDIO);
            }
            if (Build.VERSION.SDK_INT >= 33) {
                if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    req.add(Manifest.permission.POST_NOTIFICATIONS);
                }
                if (checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
                    req.add(Manifest.permission.READ_MEDIA_IMAGES);
                }
                if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                    req.add(Manifest.permission.READ_MEDIA_VIDEO);
                }
                if (checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    req.add(Manifest.permission.READ_MEDIA_AUDIO);
                }
            }
            if (Build.VERSION.SDK_INT <= 32) {
                if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    req.add(Manifest.permission.READ_EXTERNAL_STORAGE);
                }
            }
            if (Build.VERSION.SDK_INT <= 29) {
                if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    req.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
                }
            }
            if (engine != null && engine.isPackageInstalled("com.termux")
                    && checkSelfPermission("com.termux.permission.RUN_COMMAND") != PackageManager.PERMISSION_GRANTED) {
                req.add("com.termux.permission.RUN_COMMAND");
            }
            if (!req.isEmpty()) requestPermissions(req.toArray(new String[0]), 101);
        }
    }

    private void recordBrowserSavedSite(String url, String cookieHeader) {
        try {
            if (url == null || !url.startsWith("http")) return;
            String host = Uri.parse(url).getHost();
            String dom = host != null ? host.trim().toLowerCase(Locale.US) : "";
            if (dom.isEmpty()) return;
            int cnt = 0;
            if (cookieHeader != null && !cookieHeader.trim().isEmpty()) {
                for (String p : cookieHeader.split(";")) {
                    if (p != null && p.trim().contains("=")) cnt++;
                }
            }
            JSONArray cur = new JSONArray(db.getSetting("browser_saved_sites", "[]"));
            JSONArray out = new JSONArray();
            out.put(new JSONObject()
                    .put("domain", dom)
                    .put("url", url)
                    .put("cookies_count", cnt)
                    .put("headless_ready", cnt > 0)
                    .put("updated_at", System.currentTimeMillis() / 1000L));
            for (int i = 0; i < cur.length(); i++) {
                JSONObject it = cur.optJSONObject(i);
                if (it == null) continue;
                String d = it.optString("domain", "").trim().toLowerCase(Locale.US);
                if (!d.isEmpty() && !d.equals(dom)) out.put(it);
            }
            db.setSetting("browser_saved_sites", out.toString());
        } catch (Throwable ignored) {}
    }

    private void launchExternalBrowserUrl(String url) {
        if (url == null || url.trim().isEmpty()) return;
        mainHandler.post(() -> {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url.trim()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Exception e) {
                Toast.makeText(MainActivity.this, "No external browser found", Toast.LENGTH_SHORT).show();
            }
        });
    }

    @Override
    public String runBrowserAction(String op, String url, String ref, String text, String script) {
        if (geckoBrowser == null) return "{\"ok\":false,\"error\":\"GeckoView browser not initialized\"}";
        return geckoBrowser.runBrowserAction(op, url, ref, text, script);
    }

    @Override
    public String getLocalRpcUrl() {
        return localMediaPort > 0 ? ("http://127.0.0.1:" + localMediaPort + "/api/browser/action") : "";
    }

    @Override
    public String getLocalRpcToken() {
        return localBrowserRpcToken;
    }

    @Override
    public String getLocalMcpUrl() {
        return localMediaPort > 0 ? ("http://127.0.0.1:" + localMediaPort + "/mcp") : "";
    }

    @Override
    public String generateGoogleFlowVideoJson(String prompt, int aspectMode, String outMp4Path) {
        if (geckoBrowser == null) return "{\"ok\":false,\"error\":\"GeckoView browser not initialized\"}";
        return geckoBrowser.generateGoogleFlowVideo(prompt, aspectMode, new File(outMp4Path)).toString();
    }

    private void bringAppAndNotifyAuth(String prov, boolean ok, String msg) {
        try {
            Intent bringBack = new Intent(MainActivity.this, MainActivity.class);
            bringBack.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(bringBack);
        } catch (Exception ignored) {}
        if (uiWeb != null) {
            uiWeb.evaluateJavascript("window.onExternalAuthCompleted && window.onExternalAuthCompleted("
                    + JSONObject.quote(prov) + ", " + ok + ", " + JSONObject.quote(msg) + ");", null);
        }
    }

    private void handleGoogleAuthCodeAsync(String prov, String code, String clientId, String verifier, String redirectUri) {
        new Thread(() -> {
            String errMsg = "Token exchange failed";
            boolean ok = false;
            try {
                HttpURLConnection tc = (HttpURLConnection) new URL("https://oauth2.googleapis.com/token").openConnection();
                tc.setRequestMethod("POST");
                tc.setDoOutput(true);
                tc.setConnectTimeout(15000);
                tc.setReadTimeout(15000);
                tc.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                StringBuilder form = new StringBuilder();
                form.append("code=").append(URLEncoder.encode(code, "UTF-8"));
                form.append("&client_id=").append(URLEncoder.encode(clientId, "UTF-8"));
                String androidCid = db.getSetting("google_oauth_android_client_id", "");
                boolean isAndroidClient = LEGACY_JARVIS_CLIENT_ID.equals(clientId)
                        || (!androidCid.isEmpty() && androidCid.equals(clientId));
                String csec = isAndroidClient ? "" : db.getSetting("google_oauth_client_secret", "").trim();
                if (!csec.isEmpty()) {
                    form.append("&client_secret=").append(URLEncoder.encode(csec, "UTF-8"));
                }
                if (verifier != null && !verifier.isEmpty()) {
                    form.append("&code_verifier=").append(URLEncoder.encode(verifier, "UTF-8"));
                }
                form.append("&redirect_uri=").append(URLEncoder.encode(redirectUri, "UTF-8"));
                form.append("&grant_type=authorization_code");
                tc.getOutputStream().write(form.toString().getBytes(StandardCharsets.UTF_8));
                int rc = tc.getResponseCode();
                java.io.InputStream is = rc >= 400 ? tc.getErrorStream() : tc.getInputStream();
                StringBuilder sb = new StringBuilder();
                if (is != null) {
                    try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(is, StandardCharsets.UTF_8))) {
                        String l; while ((l = br.readLine()) != null) sb.append(l);
                    }
                }
                JSONObject tj = new JSONObject(sb.length() > 0 ? sb.toString() : "{}");
                String acc = tj.optString("access_token", "");
                String ref = tj.optString("refresh_token", "");
                String grantedScope = tj.optString("scope", pendingPkceScope);
                if (rc < 400 && !acc.isEmpty()) {
                    db.setSecret("oauth_token:google_oauth", acc);
                    db.setSecret("oauth_scopes:google_oauth", grantedScope);
                    db.setSecret("oauth_client:google_oauth", clientId);
                    db.setSecret("mcp_token:stitch", acc);
                    if (grantedScope.isEmpty() || grantedScope.contains("drive")) db.setSecret("mcp_token:google_drive", acc);
                    if (grantedScope.isEmpty() || grantedScope.contains("webmasters")) db.setSecret("mcp_token:google_search_console", acc);
                    if (grantedScope.isEmpty() || grantedScope.contains("analytics")) db.setSecret("mcp_token:google_analytics", acc);
                    if (!ref.isEmpty()) db.setSecret("oauth_refresh:google_oauth", ref);
                    db.ensureCatalogProviderInDb("google_oauth");
                    if (engine != null && grantedScope != null && (grantedScope.contains("generative-language") || grantedScope.contains("cloud-platform"))) {
                        engine.clearBrokenProviderAndCooldowns("google_oauth");
                    }
                    String email = "";
                    String name = "Google User";
                    try {
                        HttpURLConnection uc = (HttpURLConnection) new URL("https://www.googleapis.com/oauth2/v3/userinfo").openConnection();
                        uc.setRequestProperty("Authorization", "Bearer " + acc);
                        StringBuilder usb = new StringBuilder();
                        try (java.io.BufferedReader ubr = new java.io.BufferedReader(new java.io.InputStreamReader(uc.getInputStream(), StandardCharsets.UTF_8))) {
                            String l; while ((l = ubr.readLine()) != null) usb.append(l);
                        }
                        JSONObject uj = new JSONObject(usb.toString());
                        email = uj.optString("email", "");
                        name = uj.optString("name", email);
                    } catch (Exception ignored) {}
                    if (!email.isEmpty()) {
                        db.upsertSavedAccount(email, name, "google", "Google Account", acc, true);
                        db.setSetting("account_username", name);
                    }
                    try {
                        String bUrl = engine.getActiveBridgeBaseUrl();
                        if (!bUrl.isEmpty()) {
                            engine.bridgePostAt(bUrl, "/api/integrations/google", new JSONObject()
                                    .put("clientId", clientId).put("accessToken", acc).put("refreshToken", ref)
                                    .put("email", email).put("name", name).put("scope", grantedScope), 3500);
                        }
                    } catch (Exception ignored) {}
                    ok = true;
                    errMsg = !email.isEmpty() ? ("Signed in as " + email) : "Google Sign-In active";
                } else {
                    errMsg = tj.optString("error_description", tj.optString("error", "HTTP " + rc));
                    if (errMsg.toLowerCase(Locale.US).contains("client_secret")) {
                        errMsg += " — Add Client Secret in Settings OR tap 1-Tap Sign In via JARVIS AI.";
                    }
                }
            } catch (Exception ex) {
                errMsg = String.valueOf(ex.getMessage());
            }
            final boolean fOk = ok;
            final String fMsg = errMsg;
            mainHandler.post(() -> {
                Toast.makeText(MainActivity.this, fOk ? fMsg : ("Google Sign-In: " + fMsg), Toast.LENGTH_LONG).show();
                bringAppAndNotifyAuth(prov, fOk, fMsg);
            });
        }).start();
    }

    public class JsBridge {
        @JavascriptInterface
        public String bootstrap() {
            try {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("settings", db.getAllSettingsJson());
                o.put("providers", db.getBootstrapProvidersSummary());
                o.put("catalog_stats", db.getCatalogStatsJson());
                o.put("agents", db.listAgents());
                o.put("mcp_servers", db.getBootstrapMcpSummaryJson());
                o.put("mcp_total_count", db.getMcpTotalCount());
                o.put("saved_accounts", db.listSavedAccounts());
                o.put("skills", db.listSkills());
                o.put("skills_catalog_stats", db.getSkillsCatalogStatsJson());
                o.put("featured_skill_repos", db.getFeaturedSkillReposJson());
                o.put("cloud_auth", JarvisCloudSync.getStatusJson(db));
                o.put("slash_commands", db.listSlashCommands());
                o.put("recent_checkpoints", db.listRecentCheckpoints());
                o.put("platforms_summary", db.getPlatformVaultSummary());
                o.put("threads", db.listThreads(""));
                o.put("memories", db.listMemories());
                o.put("notes", db.listNotes());
                o.put("all_files_granted", engine.isAllFilesGranted());
                o.put("accessibility_enabled", JarvisOSAccessibilityService.instance != null);
                o.put("overlay_granted", Settings.canDrawOverlays(MainActivity.this));
                o.put("permissions", new JSONObject(getPermissionsJsonString()));
                return o.toString();
            } catch (Exception e) {
                return "{\"ok\":false}";
            }
        }

        @JavascriptInterface
        public String listThreads(String query) {
            try { return db.listThreads(query).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String createThread(String title, String project) {
            try { return db.createThread(title, project, "jarvis_os", "", "").toString(); } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public String getMessages(String threadId) {
            try { return db.getMessages(threadId).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public void switchThreadModel(String threadId, String providerId, String modelId) {
            if (engine != null) engine.clearBrokenProviderAndCooldowns(providerId);
            db.switchThreadModel(threadId, providerId, modelId);
        }

        @JavascriptInterface
        public void clearProviderQuarantine(String providerId) {
            if (engine != null) engine.clearBrokenProviderAndCooldowns(providerId);
        }

        @JavascriptInterface
        public void switchAgent(String agentId) {
            if (agentId != null && !agentId.trim().isEmpty()) {
                db.setSetting("active_agent", agentId.trim());
            }
        }

        @JavascriptInterface
        public void saveAgentToken(String agentId, String token) {
            if (agentId != null && !agentId.trim().isEmpty()) {
                db.setSecret("oauth_token:" + agentId.trim(), token == null ? "" : token.trim());
            }
        }

        @JavascriptInterface
        public String browserExec(String op, String url, String ref, String text, String script) {
            return runBrowserAction(op, url, ref, text, script);
        }

        @JavascriptInterface
        public void sendPromptAsync(String threadId, String prompt, String providerId, String modelId) {
            sendPromptWithAttachmentsAsync(threadId, prompt, providerId, modelId, "[]");
        }

        @JavascriptInterface
        public void sendPromptWithAttachmentsAsync(String threadId, String prompt, String providerId, String modelId, String attachmentsJson) {
            JarvisRuntimeHost.get(MainActivity.this).startBackgroundTurn(threadId, prompt, providerId, modelId, attachmentsJson, false);
        }

        @JavascriptInterface
        public String enqueueMessage(String threadId, String prompt, String attachmentsJson) {
            return db.enqueueMessage(threadId, prompt, attachmentsJson).toString();
        }

        @JavascriptInterface
        public String listQueue(String threadId) {
            return db.listQueue(threadId).toString();
        }

        @JavascriptInterface
        public String popNextQueued(String threadId) {
            return db.popNextQueued(threadId).toString();
        }

        @JavascriptInterface
        public String promoteQueued(String threadId, String itemId) {
            return db.promoteQueued(threadId, itemId).toString();
        }

        @JavascriptInterface
        public String removeQueued(String threadId, String itemId) {
            return db.removeQueued(threadId, itemId).toString();
        }

        @JavascriptInterface
        public String clearQueue(String threadId) {
            return db.clearQueue(threadId).toString();
        }

        @JavascriptInterface
        public void launchCameraCapture() {
            mainHandler.post(() -> {
                if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.CAMERA}, 102);
                    return;
                }
                try {
                    startActivityForResult(new Intent(MediaStore.ACTION_IMAGE_CAPTURE), REQ_CAMERA);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Camera unavailable: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void launchPhotoPicker() {
            mainHandler.post(() -> {
                try {
                    boolean canPhotoPicker = Build.VERSION.SDK_INT >= 33
                            || (Build.VERSION.SDK_INT >= 30 && android.os.ext.SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2);
                    if (canPhotoPicker) {
                        Intent pp = new Intent(MediaStore.ACTION_PICK_IMAGES);
                        pp.setType("image/*");
                        if (pp.resolveActivity(getPackageManager()) != null) {
                            startActivityForResult(pp, REQ_PHOTO);
                            return;
                        }
                    }
                    Intent pick = new Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
                    pick.setType("image/*");
                    if (pick.resolveActivity(getPackageManager()) != null) {
                        startActivityForResult(pick, REQ_PHOTO);
                        return;
                    }
                    Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                    fallback.addCategory(Intent.CATEGORY_OPENABLE);
                    fallback.setType("image/*");
                    startActivityForResult(fallback, REQ_PHOTO);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Photo picker unavailable", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void launchVideoPicker() {
            mainHandler.post(() -> {
                try {
                    boolean canPhotoPicker = Build.VERSION.SDK_INT >= 33
                            || (Build.VERSION.SDK_INT >= 30 && android.os.ext.SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2);
                    if (canPhotoPicker) {
                        Intent pp = new Intent(MediaStore.ACTION_PICK_IMAGES);
                        pp.setType("video/*");
                        if (pp.resolveActivity(getPackageManager()) != null) {
                            startActivityForResult(pp, REQ_VIDEO);
                            return;
                        }
                    }
                    Intent pick = new Intent(Intent.ACTION_PICK, MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
                    pick.setType("video/*");
                    if (pick.resolveActivity(getPackageManager()) != null) {
                        startActivityForResult(pick, REQ_VIDEO);
                        return;
                    }
                    Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                    fallback.addCategory(Intent.CATEGORY_OPENABLE);
                    fallback.setType("video/*");
                    startActivityForResult(fallback, REQ_VIDEO);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Video picker unavailable", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void launchDocumentPicker() {
            mainHandler.post(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(i, REQ_DOC);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Document picker unavailable", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void openInExternalBrowser(String url) {
            launchExternalBrowserUrl(url);
        }

        @JavascriptInterface
        public String getBrowserConsoleLogs() {
            synchronized (browserLogs) {
                return browserLogs.toString();
            }
        }

        @JavascriptInterface
        public void installGitToolAsync(String repoUrl, String name, String usageHint, String setupCmd) {
            new Thread(() -> {
                JSONObject res = engine.installGitRepoTool(repoUrl, name, usageHint, setupCmd);
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onGitToolInstalled && window.onGitToolInstalled(" + res.toString() + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void stopGeneration() {
            JarvisRuntimeHost.get(MainActivity.this).stopGeneration();
        }

        @JavascriptInterface
        public void saveProviderKeys(String providerId, String rawKeys) {
            db.addProviderKey(providerId, rawKeys);
            if (engine != null) engine.clearBrokenProviderAndCooldowns(providerId);
        }

        @JavascriptInterface
        public String removeProviderKey(String providerId, int index) {
            return db.removeProviderKey(providerId, index).toString();
        }

        @JavascriptInterface
        public String searchCatalog(String query, int limit) {
            return db.searchCatalogJson(query, limit);
        }

        @JavascriptInterface
        public String searchMcpCatalog(String query, String filterMode, int limit, int offset) {
            return db.searchMcpCatalogJson(query, filterMode, limit, offset);
        }

        @JavascriptInterface
        public String getProviderModels(String providerId) {
            return db.getProviderFullModelsJson(providerId);
        }

        @JavascriptInterface
        public String addCustomProvider(String name, String baseUrl, String proto, String defModel, String apiKey) {
            try { return db.addCustomProvider(name, baseUrl, proto, defModel, apiKey).toString(); } catch (Exception e) { return "{\"ok\":false}"; }
        }

        @JavascriptInterface
        public String deleteProvider(String providerId) {
            try { return db.deleteProvider(providerId).toString(); } catch (Exception e) { return "{\"ok\":false}"; }
        }

        @JavascriptInterface
        public void testProviderAsync(String providerId) {
            new Thread(() -> {
                JSONObject res = engine.testConnection(providerId);
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onProviderTested(" + JSONObject.quote(providerId) + "," + res.toString() + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void loadModelsAsync(String providerId) {
            new Thread(() -> {
                JSONObject res = engine.fetchModels(providerId);
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onModelsLoaded(" + JSONObject.quote(providerId) + "," + res.toString() + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void probeAndPruneAllAsync() {
            new Thread(() -> {
                JSONObject res = engine.probeAndPruneAll();
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onAllProbed && window.onAllProbed(" + res.toString() + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void verifyProviderKeysAsync(String providerId) {
            new Thread(() -> {
                JSONObject res = engine.verifyProviderKeysJson(providerId, true);
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onProviderKeysVerified && window.onProviderKeysVerified(" + JSONObject.quote(providerId) + "," + res.toString() + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void verifyAllProviderKeysAsync() {
            new Thread(() -> {
                JSONObject res = engine.verifyAllProviderKeysJson(true);
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onAllKeysVerified && window.onAllKeysVerified(" + res.toString() + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void saveSetting(String key, String value) {
            db.setSetting(key, value);
            if ("active_pet".equals(key)) {
                Intent i = new Intent(MainActivity.this, JarvisFloatingService.class);
                i.setAction(JarvisFloatingService.ACTION_UPDATE_PET);
                try { startService(i); } catch (Exception ignored) {}
            } else if ("background_mode".equals(key) || "floating_overlay_enabled".equals(key)) {
                JarvisRuntimeHost.get(MainActivity.this).syncForegroundPolicy("Ready");
            } else if ("termux_keep_wakelock".equals(key)) {
                new Thread(() -> {
                    if ("1".equals(value)) engine.acquireBridgeWakeLock("user_pref");
                    else engine.releaseBridgeWakeLockIfIdle();
                }).start();
            }
        }

        @JavascriptInterface
        public void savePlatformToken(String platform, String token) {
            db.setSecret("plat:" + platform, token == null ? "" : token.trim());
        }

        @JavascriptInterface
        public void toggleMcpServer(String sid, boolean enabled) {
            db.toggleMcpServer(sid, enabled);
        }

        @JavascriptInterface
        public void saveMcpToken(String sid, String token) {
            String val = token == null ? "" : token.trim();
            if (val.contains("code=")) {
                new Thread(() -> {
                    JSONObject res = engine.completeMcpManualInput(sid, val);
                    boolean ok = res.optBoolean("ok", false);
                    String msg = ok ? res.optString("message", "Connected!") : res.optString("error", "OAuth code exchange failed");
                    mainHandler.post(() -> {
                        uiWeb.evaluateJavascript("window.onMcpProbed && window.onMcpProbed(" + JSONObject.quote(sid) + "," + res.toString() + ");", null);
                        uiWeb.evaluateJavascript("window.onExternalAuthCompleted && window.onExternalAuthCompleted(" + JSONObject.quote("mcp:" + sid) + "," + ok + "," + JSONObject.quote(msg) + ");", null);
                    });
                }).start();
                return;
            }
            db.setSecret("mcp_token:" + sid, val);
            if (val.isEmpty()) db.setSetting("mcp_probed:" + sid, "");
        }

        @JavascriptInterface
        public String addCustomMcp(String name, String url, String authUrl, String token) {
            try { return db.registerCustomMcp(name, url, authUrl, token).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String disconnectMcp(String sid) {
            try {
                db.disconnectMcpServer(sid);
                if ("jarvis_ai".equals(sid)) {
                    try {
                        getContentResolver().call(Uri.parse("content://com.example.jarvis.auth.provider"), "mcp_disconnect", "jarvis_os", null);
                    } catch (Exception ignored) {}
                }
                return db.listMcpServers().toString();
            } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String cloneMcpAccount(String sid, String label) {
            try { return db.cloneMcpAccount(sid, label).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String saveBrowserSessionCookies(String rawUrl, String cookieHeader) {
            if (geckoBrowser != null) {
                return geckoBrowser.saveSessionCookies(rawUrl, cookieHeader).toString();
            }
            return "{\"ok\":false,\"error\":\"GeckoView browser not ready\"}";
        }

        @JavascriptInterface
        public String listBrowserSavedSites() {
            return geckoBrowser != null ? geckoBrowser.listSavedSitesJson() : "[]";
        }

        @JavascriptInterface
        public String clearBrowserSiteCookies(String hostOrUrl) {
            if (geckoBrowser == null) return "{\"ok\":false}";
            try {
                String cleanHost = hostOrUrl == null ? "" : hostOrUrl.trim().toLowerCase(Locale.US);
                if (cleanHost.startsWith("http")) {
                    String h = Uri.parse(cleanHost).getHost();
                    if (h != null) cleanHost = h.toLowerCase(Locale.US);
                }
                CookieManager cm = CookieManager.getInstance();
                if (cleanHost.isEmpty()) cm.removeAllCookies(null);
                cm.flush();
            } catch (Throwable ignored) {}
            return geckoBrowser.clearSiteCookies(hostOrUrl).toString();
        }

        @JavascriptInterface
        public void installBrowserExtensionAsync(String nameOrSource, String codeOrUrl) {
            new Thread(() -> {
                JSONObject res = geckoBrowser != null
                        ? geckoBrowser.installExtensionOrUserscript(nameOrSource, codeOrUrl)
                        : new JSONObject();
                String rs = res.toString();
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onBrowserExtensionUpdated && window.onBrowserExtensionUpdated(" + rs + ");", null));
            }).start();
        }

        @JavascriptInterface
        public String listBrowserExtensionsJson() {
            return geckoBrowser != null ? geckoBrowser.listExtensionsJson() : "{\"ok\":false,\"items\":[]}";
        }

        @JavascriptInterface
        public String toggleBrowserExtension(String extId, String action) {
            return geckoBrowser != null ? geckoBrowser.toggleOrRemoveExtension(extId, action) : "{\"ok\":false,\"items\":[]}";
        }

        @JavascriptInterface
        public void probeMcpAsync(String sid) {
            new Thread(() -> {
                JSONObject res = engine.callMcpServer(sid, "tools/list", "", new JSONObject());
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onMcpProbed && window.onMcpProbed(" + JSONObject.quote(sid) + "," + res.toString() + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void connectMcpAuthAsync(String sid) {
            new Thread(() -> {
                JSONObject prep = engine.prepareMcpOAuth(sid);
                String mode = prep.optString("mode", "");
                if ("google_oauth".equals(mode)) {
                    startGooglePkceExternalAuth("", googleScopeModeForMcp(sid));
                    mainHandler.post(() -> uiWeb.evaluateJavascript(
                            "window.onMcpAuthDone && window.onMcpAuthDone(" + JSONObject.quote(sid) + ",{\"ok\":true,\"mode\":\"google_oauth\",\"message\":\"Opened Google Sign-In in Chrome\"});", null));
                    return;
                }
                if ("direct_open".equals(mode) && ("jarvis_ai".equals(sid) || prep.optBoolean("token_saved", false))) {
                    mainHandler.post(() -> uiWeb.evaluateJavascript(
                            "window.onMcpAuthDone && window.onMcpAuthDone(" + JSONObject.quote(sid) + "," + prep.toString() + ");window.onCompanionMcpUpdated && window.onCompanionMcpUpdated();", null));
                    return;
                }
                if ("browser_oauth".equals(mode) && !prep.optString("auth_url", "").isEmpty()) {
                    String stKey = prep.optString("state", "");
                    if (!stKey.isEmpty()) pendingMcpOAuthMap.put(stKey, prep);
                    lastPendingMcpOAuth = prep;
                    openExternalAuthUrl(prep.optString("auth_url"), "mcp:" + sid);
                    mainHandler.post(() -> uiWeb.evaluateJavascript(
                            "window.onMcpAuthDone && window.onMcpAuthDone(" + JSONObject.quote(sid) + ",{\"ok\":true,\"mode\":\"browser_oauth\",\"message\":\"Opened OAuth in Chrome — returning automatically...\"});", null));
                    return;
                }
                if ("token_required".equals(mode) && !"kaggle".equals(sid) && !prep.optString("auth_url", "").isEmpty()) {
                    openInExternalBrowser(prep.optString("auth_url"));
                }
                mainHandler.post(() -> uiWeb.evaluateJavascript(
                        "window.onMcpAuthDone && window.onMcpAuthDone(" + JSONObject.quote(sid) + "," + prep.toString() + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void searchLiveMcpRegistryAsync(String query) {
            new Thread(() -> {
                JSONObject res = engine.searchLiveMcpRegistry(query);
                mainHandler.post(() -> uiWeb.evaluateJavascript(
                        "window.onLiveMcpSearch && window.onLiveMcpSearch(" + res.toString() + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void syncAntigemMcpAsync() {
            syncLocalDeviceVaultAsync();
        }

        @JavascriptInterface
        public void syncLocalDeviceVaultAsync() {
            new Thread(() -> {
                JSONObject rep = engine.syncLocalDeviceVault(true);
                mainHandler.post(() -> uiWeb.evaluateJavascript(
                        "window.onDeviceVaultSynced && window.onDeviceVaultSynced(" + rep.toString() + ", false);", null));
            }).start();
        }

        @JavascriptInterface
        public void saveNote(String title, String body) {
            db.saveNote(title, body);
        }

        @JavascriptInterface
        public String saveMemory(String title, String content) {
            db.saveMemory(title, content, "global", "always");
            try { return db.listMemories().toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String deleteMemory(String id) {
            try { return db.deleteMemory(id).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String searchMemories(String query) {
            try { return db.searchMemories(query, 60).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String backupMemoriesToSdcard() {
            try {
                File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (dl != null && (dl.exists() || dl.mkdirs())) {
                    File out = new File(dl, "JarvisOS-Memory-Backup.json");
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        fos.write(db.exportMemoriesBundleJson().getBytes(StandardCharsets.UTF_8));
                    }
                    return new JSONObject().put("ok", true).put("path", out.getAbsolutePath()).toString();
                }
            } catch (Exception e) {
                try { return new JSONObject().put("ok", false).put("error", e.getMessage()).toString(); } catch (Exception ignored) {}
            }
            return "{\"ok\":false,\"error\":\"Grant All Files Access to backup in /sdcard/Download\"}";
        }

        @JavascriptInterface
        public String restoreMemoriesFromSdcard() {
            try {
                File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                File src = new File(dl, "JarvisOS-Memory-Backup.json");
                if (!src.isFile()) return "{\"ok\":false,\"error\":\"No JarvisOS-Memory-Backup.json found in Download\"}";
                byte[] buf = new byte[(int) Math.min(src.length(), 2_000_000L)];
                try (java.io.FileInputStream fis = new java.io.FileInputStream(src)) {
                    int n = fis.read(buf);
                    String raw = n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "{}";
                    int count = db.importMemoriesBundleJson(raw);
                    return new JSONObject().put("ok", true).put("restored", count).toString();
                }
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        @JavascriptInterface
        public String restoreCheckpoint(String threadId, String messageId) {
            return db.restoreFileCheckpoint(threadId, messageId).toString();
        }

        @JavascriptInterface
        public String listSavedAccounts() {
            try { return db.listSavedAccounts().toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String upsertSavedAccount(String email, String name, String provider, String planLabel, String tokenValue, boolean activate) {
            try {
                db.upsertSavedAccount(email, name, provider, planLabel, tokenValue, activate);
                return db.listSavedAccounts().toString();
            } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String switchSavedAccount(String aid) {
            try { return db.switchSavedAccount(aid).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String signOutSavedAccount(String prov) {
            try { return db.signOutSavedAccount(prov).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String deleteSavedAccount(String aid) {
            try { return db.deleteSavedAccount(aid).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String saveSkill(String name, String desc, String instr) {
            try { return db.saveSkill(name, desc, instr).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String deleteSkill(String sid) {
            try { return db.deleteSkill(sid).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String searchSkillsCatalog(String query, String kind, int limit, int offset) {
            try { return db.searchSkillsCatalogJson(query, kind, limit, offset).toString(); }
            catch (Exception e) { return "{\"ok\":false,\"items\":[]}"; }
        }

        @JavascriptInterface
        public String activateCatalogSkill(String itemId, String kind) {
            try { return db.activateCatalogSkillJson(itemId, kind).toString(); }
            catch (Exception e) { return "{\"ok\":false}"; }
        }

        @JavascriptInterface
        public String getCloudAuthStatusJson() {
            return JarvisCloudSync.getStatusJson(db).toString();
        }

        @JavascriptInterface
        public void cloudEmailLoginAsync(String email, String password, String displayName, String mode) {
            new Thread(() -> {
                JSONObject res = JarvisCloudSync.loginAndSync(db, email, password, displayName);
                mainHandler.post(() -> {
                    if (uiWeb != null) {
                        uiWeb.evaluateJavascript("window.onCloudSyncCompleted && window.onCloudSyncCompleted(" + res.toString() + ");", null);
                    }
                });
            }).start();
        }

        @JavascriptInterface
        public void cloudSyncNowAsync(String op) {
            new Thread(() -> {
                JSONObject res = JarvisCloudSync.syncNow(db, op);
                mainHandler.post(() -> {
                    if (uiWeb != null) {
                        uiWeb.evaluateJavascript("window.onCloudSyncCompleted && window.onCloudSyncCompleted(" + res.toString() + ");", null);
                    }
                });
            }).start();
        }

        @JavascriptInterface
        public String saveSlashCommand(String cmd, String title, String tmpl) {
            try { return db.saveSlashCommand(cmd, title, tmpl).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String deleteSlashCommand(String cmd) {
            try { return db.deleteSlashCommand(cmd).toString(); } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public void requestAllFilesAccess() {
            mainHandler.post(() -> {
                if (Build.VERSION.SDK_INT >= 30) {
                    try {
                        Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                        return;
                    } catch (Exception ignored) {}
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                        return;
                    } catch (Exception ignored) {}
                }
                requestRuntimePermissions();
            });
        }

        @JavascriptInterface
        public String getPermissionStatus() {
            return getPermissionsJsonString();
        }

        @JavascriptInterface
        public String syncGoogleFromCompanion() {
            JSONObject rep = engine.syncGoogleFromCompanionApp();
            if (rep.optBoolean("synced", false)) {
                final String rStr = engine.syncLocalDeviceVault(false).toString();
                final String label = rep.optString("email", rep.optString("channel_name", "Google Connected"));
                mainHandler.post(() -> {
                    if (uiWeb != null) {
                        uiWeb.evaluateJavascript("window.onDeviceVaultSynced && window.onDeviceVaultSynced(" + rStr + ", false);", null);
                        uiWeb.evaluateJavascript("window.onExternalAuthCompleted && window.onExternalAuthCompleted('google_oauth', true, " + JSONObject.quote(label) + ");", null);
                        uiWeb.evaluateJavascript("window.onSocialStateUpdated && window.onSocialStateUpdated();", null);
                    }
                });
            }
            return rep.toString();
        }

        @JavascriptInterface
        public String startJarvisAiGoogleSignIn(String scopeMode) {
            try {
                boolean companionInstalled = engine != null && engine.isPackageInstalled("com.example.jarvis");
                if (!companionInstalled) {
                    return startGooglePkceExternalAuth(LEGACY_JARVIS_CLIENT_ID, "android_legacy");
                }
                Intent relay = new Intent();
                relay.setClassName("com.example.jarvis", "com.auto2d.studio.JarvisAuthRelayActivity");
                String smLow = scopeMode == null ? "basic" : scopeMode.trim().toLowerCase(Locale.US);
                String relayMode = ("youtube".equals(smLow) || "yt_only".equals(smLow)) ? "yt_only"
                        : ("basic".equals(smLow) ? "basic" : "workspace");
                relay.putExtra("scope_mode", relayMode);
                if (getPackageManager().resolveActivity(relay, 0) != null) {
                    mainHandler.post(() -> {
                        try {
                            startActivityForResult(relay, REQ_JARVIS_AI_AUTH);
                        } catch (Exception ex) {
                            Toast.makeText(MainActivity.this, "Could not open JARVIS AI relay: " + ex.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                    return new JSONObject().put("ok", true).put("mode", "jarvis_ai_relay")
                            .put("message", "Opening Chrome Google Sign-In via JARVIS AI (no secret needed)...").toString();
                }
                // Older JARVIS AI APK installed without JarvisAuthRelayActivity: open it cleanly to Connectors
                mainHandler.post(() -> {
                    try {
                        Intent li = getPackageManager().getLaunchIntentForPackage("com.example.jarvis");
                        if (li != null) {
                            li.putExtra("open_tab", 4);
                            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(li);
                        }
                        Toast.makeText(MainActivity.this, "Update JARVIS AI (v6.8.0) or connect Google inside JARVIS AI, then tap Sync!", Toast.LENGTH_LONG).show();
                    } catch (Exception ignored) {}
                });
                return new JSONObject().put("ok", true).put("mode", "jarvis_ai_manual")
                        .put("message", "Opened JARVIS AI Connectors — sign in Google & return to Sync.").toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        @JavascriptInterface
        public String startGooglePkceExternalAuth(String clientId) {
            return startGooglePkceExternalAuth(clientId, "youtube");
        }

        @JavascriptInterface
        public String startGooglePkceExternalAuth(String clientId, String scopeMode) {
            try {
                engine.syncLocalDeviceVault(false);
                syncLegacyAliasComponent();
                String rawSm = (scopeMode == null || scopeMode.trim().isEmpty()) ? "youtube" : scopeMode.trim().toLowerCase(Locale.US);
                boolean forceLoopback = rawSm.endsWith("_loopback");
                String sm = forceLoopback ? rawSm.replace("_loopback", "") : rawSm;

                String androidCid = db.getSetting("google_oauth_android_client_id", "").trim();
                String csec = db.getSetting("google_oauth_client_secret", "").trim();

                String cid = clientId == null ? "" : clientId.trim();
                if (cid.isEmpty() || "auto".equalsIgnoreCase(cid)) {
                    String saved = db.getSetting("google_oauth_client_id", "").trim();
                    cid = !androidCid.isEmpty() ? androidCid
                            : (!saved.isEmpty() && (!DEFAULT_ANDROID_CLIENT_ID.equals(saved) || !csec.isEmpty())
                                    ? saved : LEGACY_JARVIS_CLIENT_ID);
                }
                if ("jarvis_ai".equals(sm)) {
                    return startJarvisAiGoogleSignIn("workspace");
                }
                // Guard: 113060634580-... has custom URI disabled and Google blocks loopback without secret.
                // Switch seamlessly to LEGACY_JARVIS_CLIENT_ID with its Google-verified reverse-DNS URI scheme.
                if (DEFAULT_ANDROID_CLIENT_ID.equals(cid) && csec.isEmpty()) {
                    cid = LEGACY_JARVIS_CLIENT_ID;
                    db.setSetting("google_oauth_client_id", cid);
                }
                boolean usingCustomAndroid = !androidCid.isEmpty() && androidCid.equals(cid);
                if (csec.isEmpty() && !usingCustomAndroid && !LEGACY_JARVIS_CLIENT_ID.equals(cid)) {
                    cid = LEGACY_JARVIS_CLIENT_ID;
                }

                String redirectUri;
                if (usingCustomAndroid) {
                    redirectUri = ANDROID_REDIRECT_URI;
                } else if (LEGACY_JARVIS_CLIENT_ID.equals(cid)) {
                    redirectUri = LEGACY_REVDNS_REDIRECT_URI;
                } else {
                    redirectUri = LOOPBACK_REDIRECT_URI;
                    db.setSetting("google_oauth_client_id", cid);
                }

                String scopes = resolveGoogleScopes(sm);
                byte[] rnd = new byte[32];
                new SecureRandom().nextBytes(rnd);
                String verifier = Base64.encodeToString(rnd, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
                String challenge = Base64.encodeToString(digest, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
                String state = UUID.randomUUID().toString().replace("-", "");
                pendingPkceVerifier = verifier;
                pendingPkceClientId = cid;
                pendingPkceState = state;
                pendingPkceRedirectUri = redirectUri;
                pendingPkceScope = scopes;
                db.setSetting("pending_pkce_verifier", verifier);
                db.setSetting("pending_pkce_cid", cid);
                db.setSetting("pending_pkce_redirect", redirectUri);
                String authUrl = "https://accounts.google.com/o/oauth2/v2/auth"
                        + "?client_id=" + URLEncoder.encode(cid, "UTF-8")
                        + "&redirect_uri=" + URLEncoder.encode(redirectUri, "UTF-8")
                        + "&response_type=code"
                        + "&scope=" + URLEncoder.encode(scopes, "UTF-8")
                        + "&state=" + URLEncoder.encode(state, "UTF-8")
                        + "&access_type=offline&prompt=select_account%20consent"
                        + "&code_challenge=" + challenge
                        + "&code_challenge_method=S256";
                openExternalAuthUrl(authUrl, "google_oauth");
                return new JSONObject().put("ok", true)
                        .put("mode", redirectUri.startsWith("http://127.0.0.1") ? "loopback_pkce" : "android_pkce")
                        .put("redirect_uri", redirectUri).put("client_id", cid).toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        private String googleScopeModeForMcp(String sid) {
            if ("stitch".equals(sid)) return "basic";
            if ("google_search_console".equals(sid) || "google_analytics".equals(sid)) return "search_analytics";
            if ("google_drive".equals(sid)) return "drive";
            if ("youtube".equals(sid)) return "youtube";
            return "basic";
        }

        private String resolveGoogleScopes(String sm) {
            String clean = sm == null ? "basic" : sm.trim().toLowerCase(Locale.US);
            String base = "openid https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/userinfo.profile";
            if ("basic".equals(clean) || "stitch".equals(clean)) return base;
            if ("search_analytics".equals(clean) || "google_search_console".equals(clean) || "google_analytics".equals(clean)) {
                return base + " https://www.googleapis.com/auth/webmasters.readonly https://www.googleapis.com/auth/analytics.readonly";
            }
            if ("drive".equals(clean) || "google_drive".equals(clean)) {
                return base + " https://www.googleapis.com/auth/drive.readonly";
            }
            if ("workspace".equals(clean)) {
                return base + " https://www.googleapis.com/auth/drive.readonly https://www.googleapis.com/auth/youtube.upload "
                        + "https://www.googleapis.com/auth/youtube.readonly https://www.googleapis.com/auth/webmasters.readonly "
                        + "https://www.googleapis.com/auth/analytics.readonly";
            }
            return GOOGLE_OAUTH_SCOPES;
        }

        @JavascriptInterface
        public void runCliViaBridgeAsync(String cliName, String argsJson, String cwd) {
            new Thread(() -> {
                String bUrl = ("agy".equals(cliName) || "antigravity".equals(cliName))
                        ? engine.getActiveAgyBridgeUrl(true)
                        : engine.getActiveBridgeBaseUrlForWork();
                if (bUrl.isEmpty()) bUrl = db.getSetting("termux_bridge_url", "http://127.0.0.1:18765").trim().replaceAll("/+$", "");
                try {
                    JSONArray argsArr = new JSONArray((argsJson == null || argsJson.trim().isEmpty()) ? "[]" : argsJson);
                    JSONObject body = new JSONObject().put("cli", cliName).put("args", argsArr);
                    if (cwd != null && !cwd.trim().isEmpty()) body.put("cwd", cwd.trim());
                    HttpURLConnection c = (HttpURLConnection) new URL(bUrl + "/api/cli/run").openConnection();
                    c.setRequestMethod("POST");
                    c.setConnectTimeout(1800);
                    c.setReadTimeout(30000);
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    c.getOutputStream().write(body.toString().getBytes(StandardCharsets.UTF_8));
                    int rc = c.getResponseCode();
                    java.io.InputStream is = rc >= 400 ? c.getErrorStream() : c.getInputStream();
                    StringBuilder sb = new StringBuilder();
                    if (is != null) {
                        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(is, StandardCharsets.UTF_8))) {
                            String l; while ((l = br.readLine()) != null) sb.append(l);
                        }
                    }
                    final String resp = sb.length() > 0 ? sb.toString() : "{\"ok\":false,\"error\":\"Empty CLI response\"}";
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onCliRunDone && window.onCliRunDone(" + resp + ");", null));
                } catch (Exception ex) {
                    // Fallback: Zero-Termux Native ARM64 agy install OR direct shell execution when bridge is offline
                    if ("install_agy".equals(cliName)) {
                        JSONObject inst = JarvisHotGate.installAgyNative(MainActivity.this, (pct, msg) -> {
                            final String ev = "{\"pct\":" + pct + ",\"message\":" + JSONObject.quote(msg) + "}";
                            mainHandler.post(() -> uiWeb.evaluateJavascript("window.onNativeAgyProgress && window.onNativeAgyProgress(" + ev + ");", null));
                        });
                        final String instJson = inst.toString();
                        mainHandler.post(() -> uiWeb.evaluateJavascript("window.onCliRunDone && window.onCliRunDone(" + instJson + ");", null));
                        return;
                    }
                    try {
                        JSONArray argsArr = new JSONArray((argsJson == null || argsJson.trim().isEmpty()) ? "[]" : argsJson);
                        StringBuilder cmd = new StringBuilder(cliName);
                        for (int i = 0; i < argsArr.length(); i++) {
                            cmd.append(" ").append(argsArr.optString(i, ""));
                        }
                        String direct = engine.runTerminalDirectJson(cmd.toString(), cwd == null ? "" : cwd, false);
                        JSONObject dj = new JSONObject(direct);
                        if (dj.optBoolean("ok", false)) {
                            final String okJson = dj.toString();
                            mainHandler.post(() -> uiWeb.evaluateJavascript("window.onCliRunDone && window.onCliRunDone(" + okJson + ");", null));
                            return;
                        }
                    } catch (Exception ignored) {}
                    String errJson = "{\"ok\":false,\"error\":\"Start Termux Bridge (`jarvis-os serve`) to run " + cliName + " from Android UI.\"}";
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onCliRunDone && window.onCliRunDone(" + errJson + ");", null));
                }
            }).start();
        }

        @JavascriptInterface
        public void startPtySessionAsync(String requestedMode, int rows, int cols) {
            new Thread(() -> {
                try {
                    String req = (requestedMode == null || requestedMode.trim().isEmpty())
                            ? db.getSetting("terminal_runner", "auto").trim().toLowerCase()
                            : requestedMode.trim().toLowerCase();
                    boolean wantsExternalBridge = "auto".equals(req) || "bridge".equals(req) || "bridge_pty".equals(req) || "termux".equals(req);
                    String bridgeUrl = wantsExternalBridge ? engine.getActiveBridgeBaseUrlForWork() : "";
                    String cwdPath = db.getSetting("terminal_cwd", "");
                    File cwdDir = (cwdPath != null && !cwdPath.isEmpty() && new File(cwdPath).isDirectory())
                            ? new File(cwdPath)
                            : new File(getFilesDir(), "home");
                    if (!cwdDir.exists()) cwdDir.mkdirs();

                    String mode = "builtin_pty";
                    String cmdBin = engine.getBuiltInShellBinary();
                    String[] argv = new String[]{"ash", "-i"};
                    if (wantsExternalBridge && !bridgeUrl.isEmpty()) {
                        mode = "bridge_pty";
                    } else if ("shizuku".equals(req) && !engine.findBin("rish").isEmpty()) {
                        mode = "shizuku_pty";
                        cmdBin = engine.findBin("rish");
                        argv = new String[]{"rish"};
                    } else if ("root".equals(req) && !engine.findBin("su").isEmpty()) {
                        mode = "root_pty";
                        cmdBin = engine.findBin("su");
                        argv = new String[]{"su"};
                    }
                    String[] envp = engine.buildPtyEnvArray(cwdDir);
                    JSONObject res = ptyManager.startSession(mode, cmdBin, cwdDir.getAbsolutePath(), argv, envp, bridgeUrl,
                            rows > 0 ? rows : 32, cols > 0 ? cols : 80, new JarvisPty.StreamListener() {
                                @Override
                                public void onChunk(String sessionId, String chunk) {
                                    mainHandler.post(() -> uiWeb.evaluateJavascript(
                                            "window.onTerminalStream && window.onTerminalStream(" + JSONObject.quote(sessionId) + "," + JSONObject.quote(chunk) + ");", null));
                                }

                                @Override
                                public void onExit(String sessionId, int exitCode) {
                                    JarvisRuntimeHost.get(MainActivity.this).syncForegroundPolicy("Ready");
                                    mainHandler.post(() -> uiWeb.evaluateJavascript(
                                            "window.onTerminalSessionExit && window.onTerminalSessionExit(" + JSONObject.quote(sessionId) + "," + exitCode + ");", null));
                                }
                            });
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onTerminalSessionStarted && window.onTerminalSessionStarted(" + res.toString() + ");", null));
                } catch (Exception ex) {
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onTerminalSessionStarted && window.onTerminalSessionStarted({ok:false,error:" + JSONObject.quote(String.valueOf(ex.getMessage())) + "});", null));
                }
            }).start();
        }

        @JavascriptInterface
        public boolean sendPtyInput(String sessionId, String data) {
            return ptyManager != null && ptyManager.sendInput(sessionId, data);
        }

        @JavascriptInterface
        public void sendPtySignal(String sessionId, int sig) {
            if (ptyManager != null) ptyManager.sendSignal(sessionId, sig);
        }

        @JavascriptInterface
        public void resizePty(String sessionId, int rows, int cols) {
            if (ptyManager != null) ptyManager.resize(sessionId, rows, cols);
        }

        @JavascriptInterface
        public void closePtySession(String sessionId) {
            if (ptyManager != null) ptyManager.closeSession(sessionId);
            JarvisRuntimeHost.get(MainActivity.this).syncForegroundPolicy("Ready");
        }

        @JavascriptInterface
        public void connectTermuxAsync(boolean launchApp) {
            new Thread(() -> {
                try {
                    String active = engine.getActiveBridgeBaseUrlForWork();
                    if (!active.isEmpty()) {
                        String okJson = new JSONObject().put("ok", true).put("connected", true)
                                .put("bridge_url", active).put("message", "Termux Bridge is LIVE (" + active + ")!").toString();
                        mainHandler.post(() -> uiWeb.evaluateJavascript("window.onTermuxConnectState && window.onTermuxConnectState(" + okJson + ");", null));
                        return;
                    }
                    if (engine.isPackageInstalled("com.termux")) {
                        engine.trySilentWakeTermuxBridge();
                        for (int w = 0; w < 6; w++) {
                            Thread.sleep(250);
                            active = engine.getActiveBridgeBaseUrl();
                            if (!active.isEmpty()) {
                                String wokenJson = new JSONObject().put("ok", true).put("connected", true)
                                        .put("bridge_url", active).put("message", "Termux Bridge auto-started silently!").toString();
                                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onTermuxConnectState && window.onTermuxConnectState(" + wokenJson + ");", null));
                                return;
                            }
                        }
                    }
                    String installCmd = prepareTermuxConnectInstaller();
                    JSONObject st = new JSONObject()
                            .put("ok", true)
                            .put("connected", false)
                            .put("command", installCmd)
                            .put("termux_installed", engine.isPackageInstalled("com.termux"))
                            .put("antigem_installed", engine.isPackageInstalled("ai.antigem"))
                            .put("message", "1-tap command copied! Paste once in Termux (or AntiGem) to pair forever & enable background auto-start.");
                    mainHandler.post(() -> {
                        copyText(installCmd);
                        if (launchApp) {
                            launchTerminalAppForBridge();
                        }
                        uiWeb.evaluateJavascript("window.onTermuxConnectState && window.onTermuxConnectState(" + st.toString() + ");", null);
                    });
                } catch (Exception ex) {
                    String err = "{\"ok\":false,\"connected\":false,\"error\":" + JSONObject.quote(String.valueOf(ex.getMessage())) + "}";
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onTermuxConnectState && window.onTermuxConnectState(" + err + ");", null));
                }
            }).start();
        }

        @JavascriptInterface
        public String wakeTermuxServeIntent() {
            connectTermuxAsync(false);
            return "{\"ok\":true,\"method\":\"connect_flow\",\"message\":\"Auto-starting Termux / AntiGem Bridge silently...\"}";
        }

        @JavascriptInterface
        public void wakeAndSyncBridgeAsync() {
            new Thread(() -> {
                JSONObject out = new JSONObject();
                try {
                    engine.stageBridgeAssetToDownloads();
                    if (engine.getActiveBridgeBaseUrl().isEmpty() && engine.isPackageInstalled("com.termux")) {
                        engine.trySilentWakeTermuxBridge();
                        for (int w = 0; w < 10; w++) {
                            try { Thread.sleep(300); } catch (Exception ignored) {}
                            if (!engine.getActiveBridgeBaseUrl().isEmpty()) break;
                        }
                    }
                    boolean upgraded = false;
                    for (String b : engine.listLiveBridgeUrls(true)) {
                        try {
                            JSONObject h = engine.bridgeGetAt(b, "/api/health", 900);
                            JSONObject p = engine.bridgeGetAt(b, "/api/agy/status", 1500);
                            if (!engine.isBusyWithAgyJob() && (p.optString("error", "").startsWith("Unknown GET")
                                    || ("jarvis-termux-bridge".equals(h.optString("app")) && !AgentNativeEngine.BRIDGE_VERSION.equals(h.optString("bridge_version"))))) {
                                if (engine.ensureOldTermuxBridgeUpgraded(b)) upgraded = true;
                            }
                        } catch (Exception ignored) {}
                    }
                    if (upgraded) {
                        try { Thread.sleep(900); } catch (Exception ignored) {}
                    }
                    final JSONObject syncedRep = engine.syncLocalDeviceVault(true);
                    final String capsStr = engine.probeCapabilitiesJson();
                    final String agyStr = engine.getAgyStatusJson(true);
                    JSONObject capsObj = new JSONObject(capsStr);
                    JSONObject agyObj = new JSONObject(agyStr);
                    out.put("ok", true)
                            .put("bridge_live", capsObj.optBoolean("bridge_live", false))
                            .put("bridge_url", capsObj.optString("bridge_url", ""))
                            .put("bridge_version", capsObj.optString("bridge_version", ""))
                            .put("caps", capsObj)
                            .put("agy_status", agyObj);
                    final String oJson = out.toString();
                    mainHandler.post(() -> {
                        uiWeb.evaluateJavascript("window.onTerminalCaps && window.onTerminalCaps(" + capsStr + ");", null);
                        uiWeb.evaluateJavascript("window.onAgyStatus && window.onAgyStatus(" + agyStr + ");", null);
                        uiWeb.evaluateJavascript("window.onDeviceVaultSynced && window.onDeviceVaultSynced(" + syncedRep.toString() + ", true);", null);
                        uiWeb.evaluateJavascript("window.onBridgeSynced && window.onBridgeSynced(" + oJson + ");", null);
                    });
                } catch (Exception e) {
                    try {
                        out.put("ok", false).put("error", String.valueOf(e.getMessage()));
                    } catch (Exception ignored) {}
                    final String oJson = out.toString();
                    mainHandler.post(() -> uiWeb.evaluateJavascript(
                            "window.onBridgeSynced && window.onBridgeSynced(" + oJson + ");", null));
                }
            }).start();
        }

        @JavascriptInterface
        public void startAntigravityEngineAsync(String threadId) {
            new Thread(() -> {
                JSONObject out = new JSONObject();
                try {
                    engine.stageBridgeAssetToDownloads();
                    if (engine.getActiveBridgeBaseUrl().isEmpty() && engine.isPackageInstalled("com.termux")) {
                        engine.trySilentWakeTermuxBridge();
                        for (int w = 0; w < 8; w++) {
                            try { Thread.sleep(280); } catch (Exception ignored) {}
                            if (!engine.getActiveBridgeBaseUrl().isEmpty()) break;
                        }
                    }
                    boolean upgraded = false;
                    for (String b : engine.listLiveBridgeUrls(true)) {
                        try {
                            JSONObject h = engine.bridgeGetAt(b, "/api/health", 900);
                            JSONObject p = engine.bridgeGetAt(b, "/api/agy/status", 1500);
                            if (!engine.isBusyWithAgyJob() && (p.optString("error", "").startsWith("Unknown GET")
                                    || ("jarvis-termux-bridge".equals(h.optString("app")) && !AgentNativeEngine.BRIDGE_VERSION.equals(h.optString("bridge_version"))))) {
                                if (engine.ensureOldTermuxBridgeUpgraded(b)) upgraded = true;
                            }
                        } catch (Exception ignored) {}
                    }
                    if (upgraded) {
                        try { Thread.sleep(900); } catch (Exception ignored) {}
                    }
                    db.setSetting("active_agent", "antigravity");
                    final String capsStr = engine.probeCapabilitiesJson();
                    String rawSt = engine.getAgyStatusJson(true);
                    JSONObject agy = new JSONObject(rawSt);
                    String activeMod = agy.optString("active_model", "gemini-4-hydrogen-xhigh");
                    if (activeMod.isEmpty()) activeMod = "gemini-4-hydrogen-xhigh";
                    if (threadId != null && !threadId.trim().isEmpty() && agy.optBoolean("connected", false)) {
                        db.switchThreadModel(threadId.trim(), "antigravity", activeMod);
                    }
                    out.put("ok", true)
                            .put("bridge_live", !engine.listLiveBridgeUrls().isEmpty())
                            .put("agy_status", agy)
                            .put("active_model", activeMod);
                    final String resJson = out.toString();
                    mainHandler.post(() -> {
                        uiWeb.evaluateJavascript("window.onTerminalCaps && window.onTerminalCaps(" + capsStr + ");", null);
                        uiWeb.evaluateJavascript("window.onAntigravityStarted && window.onAntigravityStarted(" + resJson + ");", null);
                    });
                    return;
                } catch (Exception e) {
                    try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
                }
                final String resJson = out.toString();
                mainHandler.post(() -> uiWeb.evaluateJavascript(
                        "window.onAntigravityStarted && window.onAntigravityStarted(" + resJson + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void importAntigemChatsAsync(String chatId, boolean syncRecent) {
            new Thread(() -> {
                JSONObject res = engine.syncAntigemChatsBridge(chatId, 120, syncRecent);
                final String rStr = res.toString();
                mainHandler.post(() -> uiWeb.evaluateJavascript(
                        "window.onAntigemChatsImported && window.onAntigemChatsImported(" + rStr + ");", null));
            }).start();
        }

        @JavascriptInterface
        public String getAntigemSessionsJson() {
            try {
                if (engine.getActiveBridgeBaseUrl().isEmpty()) {
                    return "{\"ok\":false,\"sessions\":[],\"error\":\"Bridge offline\"}";
                }
                return engine.bridgeGetJson("/api/antigem/sessions?limit=30", 8000).toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"sessions\":[],\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        @JavascriptInterface
        public void startGithubDeviceAuthAsync(String clientId) {
            new Thread(() -> {
                try {
                    String cid = clientId == null ? "" : clientId.trim();
                    if (cid.isEmpty()) {
                        mainHandler.post(() -> uiWeb.evaluateJavascript(
                                "window.onGithubDeviceCode && window.onGithubDeviceCode({ok:false,error:'Enter GitHub OAuth App Client ID first (enable Device Flow in GitHub App), or paste a GitHub PAT token.'});", null));
                        return;
                    }
                    db.setSetting("github_oauth_client_id", cid);
                    HttpURLConnection c = (HttpURLConnection) new URL("https://github.com/login/device/code").openConnection();
                    c.setRequestMethod("POST");
                    c.setDoOutput(true);
                    c.setRequestProperty("Accept", "application/json");
                    c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                    String form = "client_id=" + URLEncoder.encode(cid, "UTF-8") + "&scope=" + URLEncoder.encode("read:user repo workflow", "UTF-8");
                    c.getOutputStream().write(form.getBytes(StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream()))) {
                        String l; while ((l = br.readLine()) != null) sb.append(l);
                    }
                    JSONObject j = new JSONObject(sb.toString());
                    String uCode = j.optString("user_code", "");
                    String devCode = j.optString("device_code", "");
                    String vUri = j.optString("verification_uri", "https://github.com/login/device");
                    int interval = Math.max(5, j.optInt("interval", 5));
                    if (uCode.isEmpty() || devCode.isEmpty()) {
                        final String errJson = new JSONObject().put("ok", false).put("error", sb.toString()).toString();
                        mainHandler.post(() -> uiWeb.evaluateJavascript(
                                "window.onGithubDeviceCode && window.onGithubDeviceCode(" + errJson + ");", null));
                        return;
                    }
                    final String codeJson = new JSONObject().put("ok", true).put("user_code", uCode).put("uri", vUri).toString();
                    mainHandler.post(() -> {
                        copyText(uCode);
                        uiWeb.evaluateJavascript("window.onGithubDeviceCode && window.onGithubDeviceCode(" + codeJson + ");", null);
                        openExternalAuthUrl(vUri, "github_oauth");
                    });
                    long deadline = System.currentTimeMillis() + 120_000L;
                    while (System.currentTimeMillis() < deadline) {
                        Thread.sleep(interval * 1000L);
                        HttpURLConnection pc = (HttpURLConnection) new URL("https://github.com/login/oauth/access_token").openConnection();
                        pc.setRequestMethod("POST");
                        pc.setDoOutput(true);
                        pc.setRequestProperty("Accept", "application/json");
                        pc.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                        String pf = "client_id=" + URLEncoder.encode(cid, "UTF-8")
                                + "&device_code=" + URLEncoder.encode(devCode, "UTF-8")
                                + "&grant_type=urn:ietf:params:oauth:device_code";
                        pc.getOutputStream().write(pf.getBytes(StandardCharsets.UTF_8));
                        StringBuilder psb = new StringBuilder();
                        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(pc.getInputStream()))) {
                            String l; while ((l = br.readLine()) != null) psb.append(l);
                        }
                        JSONObject pj = new JSONObject(psb.toString());
                        String tok = pj.optString("access_token", "");
                        if (!tok.isEmpty()) {
                            db.setSecret("oauth_token:github_oauth", tok);
                            db.setSecret("plat:github", tok);
                            db.ensureCatalogProviderInDb("github_oauth");
                            mainHandler.post(() -> uiWeb.evaluateJavascript("window.onExternalAuthCompleted && window.onExternalAuthCompleted('github_oauth', true);", null));
                            return;
                        }
                        String err = pj.optString("error", "");
                        if ("slow_down".equals(err)) interval += 5;
                        else if (!"authorization_pending".equals(err)) break;
                    }
                } catch (Exception ex) {
                    mainHandler.post(() -> uiWeb.evaluateJavascript(
                            "window.onGithubDeviceCode && window.onGithubDeviceCode(" + JSONObject.quote(String.valueOf(ex.getMessage())) + ");", null));
                }
            }).start();
        }

        @JavascriptInterface
        public void checkAgyUpdateAsync() {
            new Thread(() -> {
                String bUrl = engine.getActiveBridgeBaseUrl();
                if (bUrl.isEmpty()) bUrl = db.getSetting("termux_bridge_url", "http://127.0.0.1:18765").replaceAll("/+$", "");
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(bUrl + "/api/cli/check-update").openConnection();
                    c.setRequestMethod("POST");
                    c.setConnectTimeout(2500);
                    c.setReadTimeout(20000);
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json");
                    c.getOutputStream().write("{}".getBytes());
                    StringBuilder sb = new StringBuilder();
                    try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream()))) {
                        String l; while ((l = br.readLine()) != null) sb.append(l);
                    }
                    final String resp = sb.toString();
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onAgyCheckDone && window.onAgyCheckDone(" + resp + ");", null));
                } catch (Exception ex) {
                    final String msg = "{\"ok\":false,\"error\":\"Termux Bridge not running (`jarvis-os serve`). Run in Termux or install agy in Linux.\"}";
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onAgyCheckDone && window.onAgyCheckDone(" + msg + ");", null));
                }
            }).start();
        }

        @JavascriptInterface
        public void getAgyStatusAsync(boolean forceRefresh) {
            new Thread(() -> {
                String st = engine.getAgyStatusJson(forceRefresh);
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onAgyStatus && window.onAgyStatus(" + st + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void startAgyLoginAsync(boolean addAccount) {
            new Thread(() -> {
                String res = engine.startAgyBrowserLoginJson(addAccount);
                try {
                    JSONObject j = new JSONObject(res);
                    String loginUrl = j.optString("login_url", "");
                    if (!loginUrl.isEmpty()) {
                        openExternalAuthUrl(loginUrl, "antigravity");
                    }
                } catch (Exception ignored) {}
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onAgyLoginStarted && window.onAgyLoginStarted(" + res + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void getAgyLoginStatusAsync() {
            new Thread(() -> {
                String lst = engine.getAgyLoginStatusJson();
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onAgyLoginStatus && window.onAgyLoginStatus(" + lst + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void submitAgyCodeAsync(String code) {
            new Thread(() -> {
                String res = engine.submitAgyAuthCodeJson(code);
                String st = engine.getAgyStatusJson(true);
                mainHandler.post(() -> {
                    uiWeb.evaluateJavascript("window.onAgyCodeDone && window.onAgyCodeDone(" + res + ");", null);
                    uiWeb.evaluateJavascript("window.onAgyStatus && window.onAgyStatus(" + st + ");", null);
                });
            }).start();
        }

        @JavascriptInterface
        public void switchAgyAccountAsync(String emailOrId) {
            new Thread(() -> {
                String res = engine.switchAgyAccountJson(emailOrId);
                String st = engine.getAgyStatusJson(true);
                mainHandler.post(() -> {
                    uiWeb.evaluateJavascript("window.onAgyAccountSwitched && window.onAgyAccountSwitched(" + res + ");", null);
                    uiWeb.evaluateJavascript("window.onAgyStatus && window.onAgyStatus(" + st + ");", null);
                });
            }).start();
        }

        @JavascriptInterface
        public void snapshotAgyAccountAsync() {
            new Thread(() -> {
                engine.snapshotAgyAccountJson();
                String st = engine.getAgyStatusJson(false);
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onAgyStatus && window.onAgyStatus(" + st + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void deleteAgyAccountAsync(String emailOrId) {
            new Thread(() -> {
                engine.deleteAgyAccountJson(emailOrId);
                String st = engine.getAgyStatusJson(false);
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onAgyStatus && window.onAgyStatus(" + st + ");", null));
            }).start();
        }

        @JavascriptInterface
        public String getHotGateStatus() {
            return JarvisHotGate.getStatusJson(MainActivity.this, db).toString();
        }

        @JavascriptInterface
        public String hotGateAction(String op, String argsJson) {
            try {
                JSONObject obj = (argsJson == null || argsJson.trim().isEmpty()) ? new JSONObject() : new JSONObject(argsJson);
                if (op != null && !op.trim().isEmpty()) obj.put("op", op.trim());
                return JarvisHotGate.handleHotGateTool(MainActivity.this, db, obj).toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        @JavascriptInterface
        public void installAgyNativeAsync() {
            new Thread(() -> {
                JSONObject res = JarvisHotGate.installAgyNative(MainActivity.this, (pct, msg) -> {
                    final String ev = "{\"pct\":" + pct + ",\"message\":" + JSONObject.quote(msg) + "}";
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onNativeAgyProgress && window.onNativeAgyProgress(" + ev + ");", null));
                });
                final String rStr = res.toString();
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onNativeAgyDone && window.onNativeAgyDone(" + rStr + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void openYoutubeStudioBrowser() {
            if (geckoBrowser != null) {
                geckoBrowser.showVisibleBrowser(true, "https://studio.youtube.com");
            }
        }

        @JavascriptInterface
        public void openMiniApp(String slug) {
            try {
                JSONObject r = JarvisHotGate.handleHotGateTool(MainActivity.this, db,
                        new JSONObject().put("op", "run_mini_app").put("name", slug == null ? "" : slug));
                if (!r.optBoolean("ok", false)) {
                    mainHandler.post(() -> Toast.makeText(MainActivity.this, r.optString("error", "Mini-app not found"), Toast.LENGTH_SHORT).show());
                }
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void launchHybridSetupAsync(boolean includeAgy) {
            new Thread(() -> {
                try {
                    String cmd = prepareTermuxConnectInstaller(includeAgy);
                    mainHandler.post(() -> copyText(cmd));
                    boolean hasTermux = engine.isPackageInstalled("com.termux");
                    if (hasTermux && checkSelfPermission("com.termux.permission.RUN_COMMAND") == PackageManager.PERMISSION_GRANTED) {
                        try {
                            Intent ri = new Intent();
                            ri.setClassName("com.termux", "com.termux.app.RunCommandService");
                            ri.setAction("com.termux.RUN_COMMAND");
                            ri.putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash");
                            ri.putExtra("com.termux.RUN_COMMAND_ARGUMENTS", new String[]{"-lc", cmd});
                            ri.putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home");
                            ri.putExtra("com.termux.RUN_COMMAND_BACKGROUND", true);
                            if (Build.VERSION.SDK_INT >= 26) startForegroundService(ri);
                            else startService(ri);
                            boolean bridgeUp = false;
                            for (int w = 0; w < 6; w++) {
                                Thread.sleep(300);
                                if (!engine.getActiveBridgeBaseUrl().isEmpty()) { bridgeUp = true; break; }
                            }
                            if (bridgeUp) {
                                String j = new JSONObject().put("ok", true).put("mode", "termux_run_command")
                                        .put("command", cmd)
                                        .put("message", "Launched 1-Tap Termux auto-setup & Bridge is LIVE!").toString();
                                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onHybridSetupDone && window.onHybridSetupDone(" + j + ");", null));
                                return;
                            }
                        } catch (Exception ignored) {}
                    }
                    if (!hasTermux && includeAgy) {
                        JSONObject nat = JarvisHotGate.installAgyNative(MainActivity.this, (pct, msg) -> {
                            final String ev = "{\"pct\":" + pct + ",\"message\":" + JSONObject.quote(msg) + "}";
                            mainHandler.post(() -> uiWeb.evaluateJavascript("window.onNativeAgyProgress && window.onNativeAgyProgress(" + ev + ");", null));
                        });
                        nat.put("mode", "native_in_app");
                        nat.put("command", cmd);
                        final String nj = nat.toString();
                        mainHandler.post(() -> uiWeb.evaluateJavascript("window.onHybridSetupDone && window.onHybridSetupDone(" + nj + ");", null));
                        return;
                    }
                    final String manualJson = new JSONObject().put("ok", true).put("mode", "clipboard_launch")
                            .put("command", cmd).put("termux_installed", hasTermux)
                            .put("message", "1-Tap installer copied! Paste once in Termux to install python/git/node/ffmpeg" + (includeAgy ? "+agy" : "") + " & enable auto-start.").toString();
                    mainHandler.post(() -> {
                        copyText(cmd);
                        launchTerminalAppForBridge();
                        uiWeb.evaluateJavascript("window.onHybridSetupDone && window.onHybridSetupDone(" + manualJson + ");", null);
                    });
                } catch (Exception e) {
                    final String ej = "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onHybridSetupDone && window.onHybridSetupDone(" + ej + ");", null));
                }
            }).start();
        }

        @JavascriptInterface
        public void syncFromTermuxDaemonAsync() {
            new Thread(() -> {
                String baseUrl = engine.getActiveBridgeBaseUrl();
                if (baseUrl.isEmpty()) baseUrl = db.getSetting("termux_bridge_url", "http://127.0.0.1:18765").replaceAll("/+$", "");
                int syncedMem = 0;
                try {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(baseUrl + "/api/sync-brain").openConnection();
                    c.setConnectTimeout(4000);
                    c.setReadTimeout(10000);
                    c.setRequestMethod("POST");
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json");
                    c.getOutputStream().write("{\"import_local_tokens\":true}".getBytes());
                    int code = c.getResponseCode();
                    if (code == 200) {
                        java.net.HttpURLConnection mConn = (java.net.HttpURLConnection) new java.net.URL(baseUrl + "/api/memories").openConnection();
                        mConn.setConnectTimeout(4000);
                        mConn.setReadTimeout(10000);
                        java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(mConn.getInputStream()));
                        StringBuilder sb = new StringBuilder();
                        String l;
                        while ((l = br.readLine()) != null) sb.append(l);
                        JSONObject mRes = new JSONObject(sb.toString());
                        JSONArray mems = mRes.optJSONArray("memories");
                        if (mems != null) {
                            for (int i = 0; i < mems.length(); i++) {
                                JSONObject m = mems.getJSONObject(i);
                                db.saveMemory(m.optString("title", "Memory"), m.optString("content", ""), m.optString("scope", "global"), m.optString("mode", "always"));
                                syncedMem++;
                            }
                        }
                    }
                    JSONObject syncedRep = engine.syncLocalDeviceVault(true);
                    final String doneMsg = "Synced " + syncedMem + " memories, " + syncedRep.optInt("providers_synced", 0)
                            + " LLM APIs & " + syncedRep.optInt("mcp_synced", 0) + " MCPs!";
                    final String repStr = syncedRep.toString();
                    mainHandler.post(() -> {
                        Toast.makeText(MainActivity.this, doneMsg, Toast.LENGTH_SHORT).show();
                        uiWeb.evaluateJavascript("window.onDeviceVaultSynced && window.onDeviceVaultSynced(" + repStr + ", false);", null);
                        uiWeb.evaluateJavascript("window.boot && boot();", null);
                    });
                } catch (Exception e) {
                    mainHandler.post(() -> Toast.makeText(MainActivity.this, "Run `jarvis-os serve` in Termux first to pull desktop/Termux brain", Toast.LENGTH_LONG).show());
                }
            }).start();
        }

        @JavascriptInterface
        public void showEmbeddedBrowser(boolean visible, String url) {
            if (geckoBrowser != null) geckoBrowser.showVisibleBrowser(visible, url);
        }

        @JavascriptInterface
        public void openOAuthUrl(String url) {
            openExternalAuthUrl(url, "google_oauth");
        }

        @JavascriptInterface
        public void openExternalAuthUrl(String url, String providerId) {
            pendingAuthProvider = (providerId == null || providerId.isEmpty()) ? "google_oauth" : providerId;
            if (url != null) {
                java.util.regex.Matcher pm = java.util.regex.Pattern.compile("(?:127\\.0\\.0\\.1|localhost)(?::|%3A)(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(url);
                if (pm.find()) {
                    int lbPort = 48123;
                    try { lbPort = Integer.parseInt(pm.group(1)); } catch (Exception ignored) {}
                    startLoopbackReceiver(pendingAuthProvider, lbPort);
                }
            }
            mainHandler.post(() -> {
                try {
                    // Hide embedded GeckoView UI cleanly & launch device's default external browser for OAuth callbacks
                    if (geckoBrowser != null) geckoBrowser.showVisibleBrowser(false, "");
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Exception ex) {
                    Toast.makeText(MainActivity.this, "No browser found for sign-in: " + ex.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        private synchronized void startLoopbackReceiver(String prov, int port) {
            try {
                if (activeLoopbackSocket != null && !activeLoopbackSocket.isClosed() && activeLoopbackSocket.getLocalPort() == port) {
                    return;
                }
                if (activeLoopbackSocket != null && !activeLoopbackSocket.isClosed()) {
                    activeLoopbackSocket.close();
                }
            } catch (Exception ignored) {}
            java.net.ServerSocket boundSocket = null;
            try {
                boundSocket = new java.net.ServerSocket();
                boundSocket.setReuseAddress(true);
                boundSocket.bind(new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), port), 32);
                boundSocket.setSoTimeout(300000);
                activeLoopbackSocket = boundSocket;
            } catch (Exception bindEx) {
                try { if (boundSocket != null) boundSocket.close(); } catch (Exception ignored) {}
                final String bErr = "Loopback bind failed on port " + port + ": " + bindEx.getMessage();
                mainHandler.post(() -> Toast.makeText(MainActivity.this, bErr, Toast.LENGTH_LONG).show());
                return;
            }
            final java.net.ServerSocket ss = boundSocket;
            final JarvisRuntimeHost rtHost = JarvisRuntimeHost.get(MainActivity.this);
            rtHost.beginBackgroundJob("JarvisOS Sign-In Active", "Waiting for Chrome callback...");
            new Thread(() -> {
                final String corsHeaders =
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                        "Access-Control-Allow-Headers: *\r\n" +
                        "Access-Control-Allow-Private-Network: true\r\n";
                try {
                    long deadline = System.currentTimeMillis() + 300000L;
                    while (System.currentTimeMillis() < deadline && !ss.isClosed()) {
                        java.net.Socket s = ss.accept();
                        try {
                            s.setSoTimeout(10000);
                            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream()));
                            String reqLine = br.readLine();
                            String hdrLine;
                            while ((hdrLine = br.readLine()) != null && !hdrLine.isEmpty()) {
                                // Drain request headers cleanly before closing/responding to avoid TCP RST
                            }
                            String[] parts = reqLine != null ? reqLine.trim().split("\\s+") : new String[0];
                            String httpMethod = parts.length >= 1 ? parts[0].toUpperCase(Locale.US) : "GET";
                            String path = parts.length >= 2 ? parts[1] : "";
                            if ("OPTIONS".equals(httpMethod)) {
                                java.io.OutputStream oos = s.getOutputStream();
                                oos.write(("HTTP/1.1 204 No Content\r\n" + corsHeaders + "Content-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                                oos.flush();
                                s.close();
                                continue;
                            }
                            if (path.startsWith("/favicon.ico") || (!path.startsWith("/oauth/") && !path.startsWith("/oauth2"))) {
                                java.io.OutputStream eos = s.getOutputStream();
                                eos.write(("HTTP/1.1 " + (path.startsWith("/favicon.ico") ? "204 No Content" : "404 Not Found") + "\r\n" + corsHeaders + "Content-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                                eos.flush();
                                s.close();
                                continue;
                            }
                            Uri fakeUri = Uri.parse("jarvisos://auth/callback" + (path.contains("?") ? path.substring(path.indexOf('?')) : ""));
                            String err = fakeUri.getQueryParameter("error");
                            String errDesc = fakeUri.getQueryParameter("error_description");
                            String code = fakeUri.getQueryParameter("code");
                            String tok = fakeUri.getQueryParameter("access_token");
                            String st = fakeUri.getQueryParameter("state");

                            if (path.startsWith("/oauth/mcp-callback") || (prov != null && prov.startsWith("mcp:"))) {
                                if ((err == null || err.isEmpty()) && (code == null || code.isEmpty()) && (tok == null || tok.isEmpty())) {
                                    // Tolerate pre-navigation / health checks without consuming pending OAuth state
                                    java.io.OutputStream pos = s.getOutputStream();
                                    byte[] pingJson = "{\"ok\":true,\"app\":\"jarvis-os\"}".getBytes(StandardCharsets.UTF_8);
                                    pos.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" + corsHeaders + "Content-Length: " + pingJson.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                                    pos.write(pingJson);
                                    pos.flush();
                                    s.close();
                                    continue;
                                }
                                JSONObject pend = (st != null && !st.isEmpty()) ? pendingMcpOAuthMap.remove(st) : null;
                                if (pend == null && st != null && !st.isEmpty()) {
                                    String rawSt = db.getSetting("mcp_pending_state:" + st, "").trim();
                                    if (rawSt.startsWith("{")) pend = new JSONObject(rawSt);
                                }
                                if (pend == null) pend = lastPendingMcpOAuth;
                                if (pend == null) {
                                    String rawPend = db.getSetting("pending_mcp_oauth_json", "").trim();
                                    if (rawPend.startsWith("{")) pend = new JSONObject(rawPend);
                                }
                                String sid = (pend != null && !pend.optString("id", "").isEmpty()) ? pend.optString("id") : (prov != null ? prov.replace("mcp:", "") : "");
                                String expectedState = pend != null ? pend.optString("state", "") : "";
                                JSONObject exRes;
                                if (err != null && !err.isEmpty()) {
                                    exRes = new JSONObject().put("ok", false).put("error", err + (errDesc != null && !errDesc.isEmpty() ? (": " + errDesc) : ""));
                                } else if (pend == null || code == null || code.isEmpty()) {
                                    exRes = new JSONObject().put("ok", false).put("error", "Missing authorization code or expired session — tap Sign In again.");
                                } else if (!expectedState.isEmpty() && st != null && !st.isEmpty() && !expectedState.equals(st)) {
                                    exRes = new JSONObject().put("ok", false).put("error", "OAuth state mismatch");
                                } else {
                                    if (st != null && !st.isEmpty()) db.setSetting("mcp_pending_state:" + st, "");
                                    if (lastPendingMcpOAuth == pend) lastPendingMcpOAuth = null;
                                    if (pendingMcpOAuthMap.isEmpty()) db.setSetting("pending_mcp_oauth_json", "");
                                    exRes = engine.exchangeMcpOAuthCode(pend, code);
                                }
                                boolean ok = exRes.optBoolean("ok", false);
                                String msgTxt = ok
                                        ? exRes.optString("message", "Connected!")
                                        : exRes.optString("error", "Token exchange failed");
                                String safeHeading = android.text.Html.escapeHtml(ok ? ("Connected " + sid + "!") : ("Sign-In Failed (" + sid + ")"));
                                String safeBody = android.text.Html.escapeHtml(msgTxt);
                                String htmlMcp = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" + corsHeaders + "Connection: close\r\n\r\n" +
                                        "<!DOCTYPE html><html><body style='background:#0B1020;color:#F8FAFC;font-family:sans-serif;text-align:center;padding:40px'>" +
                                        "<h2 style='color:" + (ok ? "#34D399" : "#F87171") + "'>" + safeHeading + "</h2><p>" + safeBody + "</p>" +
                                        "<script>setTimeout(function(){location.href='com.israil.jarvisos://auth_done';},350);</script></body></html>";
                                java.io.OutputStream mos = s.getOutputStream();
                                mos.write(htmlMcp.getBytes(StandardCharsets.UTF_8));
                                mos.flush();
                                s.close();
                                final JSONObject fExRes = exRes;
                                final String fSid = sid;
                                final String fMsg = msgTxt;
                                mainHandler.post(() -> {
                                    try {
                                        Intent bringBack = new Intent(MainActivity.this, MainActivity.class);
                                        bringBack.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                                        startActivity(bringBack);
                                    } catch (Exception ignored) {}
                                    uiWeb.evaluateJavascript("window.onMcpProbed && window.onMcpProbed(" + JSONObject.quote(fSid) + "," + fExRes.toString() + ");", null);
                                    uiWeb.evaluateJavascript("window.onExternalAuthCompleted && window.onExternalAuthCompleted(" + JSONObject.quote("mcp:" + fSid) + "," + ok + "," + JSONObject.quote(fMsg) + ");", null);
                                });
                                if (pendingMcpOAuthMap.isEmpty()) break;
                                continue;
                            }

                            java.io.OutputStream os = s.getOutputStream();
                            String htmlResp = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" + corsHeaders + "Connection: close\r\n\r\n" +
                                    "<!DOCTYPE html><html><body style='background:#0B1020;color:#F8FAFC;font-family:sans-serif;text-align:center;padding:40px'>" +
                                    "<h2>JarvisOS Sign-In Complete!</h2><p>Returning to JarvisOS...</p>" +
                                    "<script>setTimeout(function(){location.href='com.israil.jarvisos://auth_done';},250);</script></body></html>";
                            os.write(htmlResp.getBytes(StandardCharsets.UTF_8));
                            os.flush();
                            s.close();
                            if (err != null && !err.isEmpty()) {
                                String msg = err + (errDesc != null && !errDesc.isEmpty() ? (": " + errDesc) : "");
                                mainHandler.post(() -> bringAppAndNotifyAuth(prov, false, msg));
                                break;
                            }
                            if (tok != null && !tok.isEmpty()) {
                                db.setSecret("oauth_token:" + prov, tok);
                                db.setSecret("mcp_token:" + prov, tok);
                                db.ensureCatalogProviderInDb(prov);
                                mainHandler.post(() -> bringAppAndNotifyAuth(prov, true, "Signed in"));
                                break;
                            } else if (code != null && !code.isEmpty()) {
                                db.setSecret("oauth_code:" + prov, code);
                                db.ensureCatalogProviderInDb(prov);
                                if ("google_oauth".equals(prov) && !pendingPkceVerifier.isEmpty() && !pendingPkceClientId.isEmpty()) {
                                    if (!pendingPkceState.isEmpty() && st != null && !st.isEmpty() && !pendingPkceState.equals(st)) {
                                        mainHandler.post(() -> bringAppAndNotifyAuth(prov, false, "OAuth state mismatch"));
                                        break;
                                    }
                                    handleGoogleAuthCodeAsync(prov, code, pendingPkceClientId, pendingPkceVerifier, LOOPBACK_REDIRECT_URI);
                                } else {
                                    mainHandler.post(() -> bringAppAndNotifyAuth(prov, true, "Authorized"));
                                }
                                break;
                            }
                        } catch (Exception innerEx) {
                            try { s.close(); } catch (Exception ignored) {}
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    try { ss.close(); } catch (Exception ignored) {}
                    if (activeLoopbackSocket == ss) activeLoopbackSocket = null;
                    rtHost.endBackgroundJob("Ready");
                }
            }).start();
        }

        @JavascriptInterface
        public String forkThread(String srcThreadId) {
            try { return db.forkThread(srcThreadId, " (Fork)").toString(); } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public void regenerateTurnAsync(String threadId, String providerId, String modelId) {
            JarvisRuntimeHost.get(MainActivity.this).startBackgroundTurn(threadId, "", providerId, modelId, "[]", true);
        }

        @JavascriptInterface
        public void speakText(String text) {
            if (text == null || text.trim().isEmpty()) return;
            final String capped = text.length() > 900 ? text.substring(0, 900) : text;
            com.israil.jarvisos.media.NeuralTtsEngine.stopLivePlayback();
            if (tts != null) try { tts.stop(); } catch (Exception ignored) {}
            new Thread(() -> {
                com.israil.jarvisos.media.MediaPrefsAdapter prefs = new com.israil.jarvisos.media.MediaPrefsAdapter(db);
                boolean ok = com.israil.jarvisos.media.NeuralTtsEngine.speakLiveBlocking(
                        MainActivity.this, prefs, capped, false, null);
                if (!ok && tts != null) {
                    String clean = com.israil.jarvisos.media.NeuralTtsEngine.cleanSpeechText(capped);
                    if (!clean.isEmpty()) {
                        tts.speak(clean.length() > 600 ? clean.substring(0, 600) : clean, TextToSpeech.QUEUE_FLUSH, null, "j_tts");
                    }
                }
            }, "jarvis-neural-speak").start();
        }

        @JavascriptInterface
        public void stopSpeaking() {
            com.israil.jarvisos.media.NeuralTtsEngine.stopLivePlayback();
            if (tts != null) try { tts.stop(); } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void copyText(String text) {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("JarvisOS", text));
            mainHandler.post(() -> Toast.makeText(MainActivity.this, "Copied!", Toast.LENGTH_SHORT).show());
        }

        @JavascriptInterface
        public void startVoiceListen() {
            mainHandler.post(() -> {
                if (!SpeechRecognizer.isRecognitionAvailable(MainActivity.this)) {
                    uiWeb.evaluateJavascript("window.onVoiceError('Speech recognition unavailable');", null);
                    return;
                }
                if (sr == null) sr = SpeechRecognizer.createSpeechRecognizer(MainActivity.this);
                sr.setRecognitionListener(new RecognitionListener() {
                    @Override public void onReadyForSpeech(Bundle params) {}
                    @Override public void onBeginningOfSpeech() {}
                    @Override public void onRmsChanged(float rmsdB) {}
                    @Override public void onBufferReceived(byte[] buffer) {}
                    @Override public void onEndOfSpeech() {}
                    @Override public void onError(int error) {
                        uiWeb.evaluateJavascript("window.onVoiceError('Mic error " + error + "');", null);
                    }
                    @Override public void onResults(Bundle results) {
                        ArrayList<String> matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (matches != null && !matches.isEmpty()) {
                            uiWeb.evaluateJavascript("window.onVoiceResult(" + JSONObject.quote(matches.get(0)) + ");", null);
                        }
                    }
                    @Override public void onPartialResults(Bundle partialResults) {}
                    @Override public void onEvent(int eventType, Bundle params) {}
                });
                Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN");
                sr.startListening(i);
            });
        }

        @JavascriptInterface
        public void toggleFloatingOverlay() {
            if (!Settings.canDrawOverlays(MainActivity.this)) {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
                startActivity(i);
                return;
            }
            boolean cur = "1".equals(db.getSetting("floating_overlay_enabled", "0"));
            Intent svc = new Intent(MainActivity.this, JarvisFloatingService.class);
            svc.setAction(cur ? JarvisFloatingService.ACTION_HIDE_OVERLAY : JarvisFloatingService.ACTION_SHOW_OVERLAY);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
            if (!cur) moveTaskToBack(true);
        }

        @JavascriptInterface
        public void openAccessibilitySettings() {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        }

        @JavascriptInterface
        public String runTerminalCmd(String cmd) {
            return engine.runTerminalDirectJson(cmd, "", false);
        }

        @JavascriptInterface
        public void runTerminalAsync(String cmd, String cwd, boolean background) {
            new Thread(() -> {
                String res = engine.runTerminalDirectJson(cmd, cwd, background);
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onTerminalDone && window.onTerminalDone(" + res + ");", null));
            }).start();
        }

        @JavascriptInterface
        public void probeTerminalCapsAsync() {
            new Thread(() -> {
                String res = engine.probeCapabilitiesJson();
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onTerminalCaps && window.onTerminalCaps(" + res + ");", null));
            }).start();
        }

        @JavascriptInterface
        public String manageTerminalTask(String action, String taskId, String input) {
            return engine.manageShellTask(action, taskId, input);
        }

        @JavascriptInterface
        public String listFiles(String dirPath) {
            try {
                boolean allGranted = engine.isAllFilesGranted();
                java.io.File fallbackDir = new java.io.File(getFilesDir(), "projects");
                if (!fallbackDir.exists()) fallbackDir.mkdirs();
                java.io.File dir;
                if (dirPath == null || dirPath.trim().isEmpty()) {
                    java.io.File ext = android.os.Environment.getExternalStorageDirectory();
                    dir = (allGranted && ext != null && ext.isDirectory()) ? ext : fallbackDir;
                } else {
                    dir = new java.io.File(dirPath.trim());
                }
                java.io.File[] children = dir.listFiles();
                if (children == null) {
                    dir = fallbackDir;
                    children = dir.listFiles();
                }
                JSONArray arr = new JSONArray();
                if (children != null) {
                    java.util.Arrays.sort(children, (a, b) -> {
                        if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                        return a.getName().compareToIgnoreCase(b.getName());
                    });
                    for (int i = 0; i < Math.min(children.length, 120); i++) {
                        java.io.File f = children[i];
                        arr.put(new JSONObject()
                                .put("name", f.getName())
                                .put("path", f.getAbsolutePath())
                                .put("isDir", f.isDirectory())
                                .put("size", f.length()));
                    }
                }
                return new JSONObject().put("ok", true).put("all_files_granted", allGranted)
                        .put("cwd", dir.getAbsolutePath()).put("entries", arr).toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"all_files_granted\":false,\"entries\":[]}";
            }
        }

        @JavascriptInterface
        public String readFileText(String filePath) {
            try {
                JSONObject o = new JSONObject().put("path", filePath);
                return engine.executeTool("read_file", o, "ide", "ide", new ArrayList<>());
            } catch (Exception e) {
                return "{\"ok\":false}";
            }
        }

        @JavascriptInterface
        public String saveFileText(String filePath, String content) {
            try {
                JSONObject o = new JSONObject().put("path", filePath).put("content", content);
                return engine.executeTool("write_file", o, "ide", "ide", new ArrayList<>());
            } catch (Exception e) {
                return "{\"ok\":false}";
            }
        }

        private JSONObject wrapCmd(String cmd) {
            JSONObject o = new JSONObject();
            try { o.put("command", cmd); } catch (Exception ignored) {}
            return o;
        }
        @JavascriptInterface
        public void openTerminalAppPkg(String pkgName) {
            mainHandler.post(() -> {
                if (pkgName != null && !pkgName.isEmpty()) {
                    try {
                        Intent li = getPackageManager().getLaunchIntentForPackage(pkgName);
                        if (li != null) {
                            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(li);
                            return;
                        }
                    } catch (Exception ignored) {}
                }
                launchTerminalAppForBridge();
            });
        }

        @JavascriptInterface
        public String getAdsStatusJson() {
            return adsManager != null ? adsManager.getStatusJson().toString() : "{}";
        }

        @JavascriptInterface
        public void watchRewardedAd() {
            if (adsManager == null) {
                Toast.makeText(MainActivity.this, "Ads engine initializing...", Toast.LENGTH_SHORT).show();
                return;
            }
            mainHandler.post(() -> adsManager.showRewarded(
                () -> {
                    Toast.makeText(MainActivity.this, "+1 Pro Boost Credit Unlocked!", Toast.LENGTH_SHORT).show();
                    if (uiWeb != null) {
                        uiWeb.evaluateJavascript("window.onRewardedAdEarned && window.onRewardedAdEarned(true," + adsManager.getBonusCredits() + ");", null);
                        uiWeb.evaluateJavascript("window.onAdsStatusUpdated && window.onAdsStatusUpdated(" + adsManager.getStatusJson().toString() + ");", null);
                    }
                },
                () -> {
                    Toast.makeText(MainActivity.this, "Rewarded ad loading — try again in a few seconds.", Toast.LENGTH_SHORT).show();
                    if (uiWeb != null) {
                        uiWeb.evaluateJavascript("window.onRewardedAdEarned && window.onRewardedAdEarned(false," + adsManager.getBonusCredits() + ");", null);
                    }
                }
            ));
        }

        @JavascriptInterface
        public void showInterstitialAd() {
            if (adsManager == null) {
                Toast.makeText(MainActivity.this, "Ads engine initializing...", Toast.LENGTH_SHORT).show();
                return;
            }
            mainHandler.post(() -> adsManager.showInterstitialExplicit(() -> {
                Toast.makeText(MainActivity.this, "Interstitial loading — retrying automatically.", Toast.LENGTH_SHORT).show();
                if (uiWeb != null) {
                    uiWeb.evaluateJavascript("window.onAdsStatusUpdated && window.onAdsStatusUpdated(" + adsManager.getStatusJson().toString() + ");", null);
                }
            }));
        }

        @JavascriptInterface
        public void triggerNaturalAdBreak() {
            if (adsManager != null) {
                mainHandler.post(() -> adsManager.showInterstitialWithPlacement("coder_turn_complete", true));
            }
        }

        @JavascriptInterface
        public void triggerAdPlacement(String placement) {
            if (adsManager != null) {
                String p = (placement == null || placement.trim().isEmpty()) ? "coder_turn_complete" : placement.trim();
                mainHandler.post(() -> adsManager.showInterstitialWithPlacement(p, true));
            }
        }

        @JavascriptInterface
        public boolean openSponsorAd(String sourceTag) {
            if (adsManager == null) {
                Toast.makeText(MainActivity.this, "Ads engine initializing...", Toast.LENGTH_SHORT).show();
                return false;
            }
            mainHandler.post(() -> adsManager.openSponsorAd(sourceTag == null ? "jarvisos_card" : sourceTag));
            return true;
        }

        @JavascriptInterface
        public void launchAdInspector() {
            if (adsManager != null) {
                boolean was = adsManager.isTestSuiteEnabled();
                mainHandler.post(adsManager::launchTestSuite);
                if (!was) {
                    Toast.makeText(MainActivity.this, "Test Suite ON — reopen JarvisOS once if Inspector waits.", Toast.LENGTH_SHORT).show();
                }
            }
        }

        @JavascriptInterface
        public void toggleAdsTestSuite() {
            if (adsManager == null) return;
            boolean next = !adsManager.isTestSuiteEnabled();
            adsManager.setTestSuiteEnabled(next);
            mainHandler.post(() -> {
                if (uiWeb != null) {
                    uiWeb.evaluateJavascript("window.onAdsStatusUpdated && window.onAdsStatusUpdated(" + adsManager.getStatusJson().toString() + ");", null);
                }
                Toast.makeText(MainActivity.this, next ? "Test Suite ON (reopen once for test fill)" : "Test Suite OFF (Live mode)", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void reloadAds() {
            if (adsManager != null) {
                mainHandler.post(adsManager::reloadAllAds);
                Toast.makeText(MainActivity.this, "Refreshing LevelPlay ad units...", Toast.LENGTH_SHORT).show();
            }
        }

        @JavascriptInterface
        public void saveSponsorAdUrl(String url) {
            db.setSetting("sponsor_ad_url", url == null ? "" : url.trim());
            if (adsManager != null) {
                mainHandler.post(() -> {
                    adsManager.reloadAllAds();
                    if (uiWeb != null) {
                        uiWeb.evaluateJavascript("window.onAdsStatusUpdated && window.onAdsStatusUpdated(" + adsManager.getStatusJson().toString() + ");", null);
                    }
                });
            }
            Toast.makeText(MainActivity.this, (url == null || url.trim().isEmpty()) ? "Sponsor fallback cleared." : "Sponsor fallback saved!", Toast.LENGTH_SHORT).show();
        }

        @JavascriptInterface
        public void copyAdsGaid() {
            if (adsManager == null) return;
            String gaid = adsManager.getStatusJson().optString("gaid", "");
            if (!gaid.isEmpty()) {
                copyText(gaid);
                Toast.makeText(MainActivity.this, "GAID copied: " + gaid, Toast.LENGTH_SHORT).show();
            }
        }

        @JavascriptInterface
        public boolean isCompanionJarvisInstalled() {
            return engine != null && engine.isPackageInstalled("com.example.jarvis");
        }

        @JavascriptInterface
        public void openJarvisAiApp() {
            mainHandler.post(() -> {
                try {
                    Intent li = getPackageManager().getLaunchIntentForPackage("com.example.jarvis");
                    if (li != null) {
                        li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(li);
                        return;
                    }
                } catch (Exception ignored) {}
                Toast.makeText(MainActivity.this, "Install JARVIS AI (com.example.jarvis) to use Companion Voice Link.", Toast.LENGTH_LONG).show();
            });
        }

        @JavascriptInterface
        public String getRuntimeStateJson() {
            return JarvisRuntimeHost.get(MainActivity.this).getRuntimeSnapshotJson().toString();
        }

        @JavascriptInterface
        public boolean isBatteryOptimizationIgnored() {
            return isIgnoringBatteryOptimizations();
        }

        @JavascriptInterface
        public void requestIgnoreBatteryOptimization() {
            mainHandler.post(() -> {
                if (Build.VERSION.SDK_INT >= 23) {
                    try {
                        Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                        return;
                    } catch (Exception ignored) {}
                    try {
                        startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public String getFileContentUri(String absPath) {
            if (absPath == null || absPath.trim().isEmpty()) return "";
            String clean = absPath.trim();
            if (clean.startsWith("http://") || clean.startsWith("https://") || clean.startsWith("content://")) return clean;
            if (clean.startsWith("file://")) clean = clean.substring(7);
            try {
                File f = new File(clean);
                if (localMediaPort > 0 && f.isFile()) {
                    return "http://127.0.0.1:" + localMediaPort + "/stream?p=" + URLEncoder.encode(f.getAbsolutePath(), "UTF-8");
                }
            } catch (Exception ignored) {}
            return com.israil.jarvisos.media.JarvisMediaProvider.uriForWorkspaceFile(clean).toString();
        }

        @JavascriptInterface
        public void removeVideoWatermarkAsync(String pathOrUrl, String company) {
            new Thread(() -> {
                mainHandler.post(() -> Toast.makeText(MainActivity.this, "Removing watermark...", Toast.LENGTH_SHORT).show());
                JSONObject res = AgentNativeEngine.removeVideoWatermarkSmart(MainActivity.this, db, engine, pathOrUrl, company, "");
                try {
                    String vp = res.optString("video_path", "");
                    if (!vp.isEmpty()) {
                        res.put("video_uri", getFileContentUri(vp));
                    }
                } catch (Exception ignored) {}
                final String payload = res.toString();
                mainHandler.post(() -> {
                    if (res.optBoolean("ok", false)) {
                        Toast.makeText(MainActivity.this, res.optBoolean("cleaned", false)
                                ? "Watermark removed cleanly!" : "Video ready (no watermark box found).", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(MainActivity.this, "Watermark failed: " + res.optString("error", "error"), Toast.LENGTH_LONG).show();
                    }
                    if (uiWeb != null) {
                        uiWeb.evaluateJavascript("window.onWatermarkRemoved && window.onWatermarkRemoved(" + JSONObject.quote(payload) + ");", null);
                    }
                });
            }, "jarvis-wm-clean").start();
        }

        @JavascriptInterface
        public String getOfflineVoiceStatus() {
            return com.israil.jarvisos.media.OfflineSherpaTts.getStatusJson(MainActivity.this);
        }

        @JavascriptInterface
        public String downloadOfflineVoicePack(String packId) {
            final String pid = (packId == null || packId.trim().isEmpty()) ? "piper_rohan" : packId.trim();
            new Thread(() -> {
                java.io.File dir = com.israil.jarvisos.media.OfflineSherpaTts.ensurePackInstalled(
                        MainActivity.this, pid, true, (pct, stage) ->
                                uiWeb.post(() -> uiWeb.evaluateJavascript(
                                        "window.onOfflineVoiceProgress && window.onOfflineVoiceProgress("
                                                + JSONObject.quote(pid) + "," + pct + "," + JSONObject.quote(stage) + ");",
                                        null))
                );
                boolean ok = dir != null;
                uiWeb.post(() -> uiWeb.evaluateJavascript(
                        "window.onOfflineVoiceProgress && window.onOfflineVoiceProgress("
                                + JSONObject.quote(pid) + "," + (ok ? 100 : -1) + ","
                                + JSONObject.quote(ok ? "Offline neural voice ready!" : "Download failed — check network") + ");",
                        null));
            }, "jarvisos-sherpa-dl").start();
            return "{\"started\":true}";
        }

        @JavascriptInterface
        public void openMediaOrFile(String pathOrUri) {
            if (pathOrUri == null || pathOrUri.trim().isEmpty()) return;
            String s0 = pathOrUri.trim();
            if (s0.startsWith("http://") || s0.startsWith("https://")) {
                openInExternalBrowser(s0);
                return;
            }
            mainHandler.post(() -> {
                try {
                    String s = s0;
                    Uri uri = s.startsWith("content://") ? Uri.parse(s)
                            : com.israil.jarvisos.media.JarvisMediaProvider.uriForWorkspaceFile(s);
                    String mime = getContentResolver().getType(uri);
                    if (mime == null || mime.isEmpty()) mime = "*/*";
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(uri, mime);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, "Open with"));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Cannot open file: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public String setVoiceConfig(String ttsProvider, String elevenVoiceId, String edgeVoiceName, String elevenKey) {
            try {
                com.israil.jarvisos.media.MediaPrefsAdapter prefs = new com.israil.jarvisos.media.MediaPrefsAdapter(db);
                if (ttsProvider != null && !ttsProvider.trim().isEmpty()) prefs.setTtsProvider(ttsProvider.trim());
                if (elevenVoiceId != null && !elevenVoiceId.trim().isEmpty()) prefs.setElevenLabsVoiceId(elevenVoiceId.trim());
                if (edgeVoiceName != null && !edgeVoiceName.trim().isEmpty()) prefs.setJarvisVoiceName(edgeVoiceName.trim());
                if (elevenKey != null && !elevenKey.trim().isEmpty()) {
                    prefs.setElevenLabsKey(elevenKey.trim());
                    db.setSecret("mcp_token:elevenlabs", elevenKey.trim());
                }
                return new JSONObject().put("ok", true)
                        .put("tts_provider", prefs.getTtsProvider())
                        .put("elevenlabs_voice_id", prefs.getElevenLabsVoiceId())
                        .put("jarvis_voice_name", prefs.getJarvisVoiceName())
                        .put("has_elevenlabs_key", !prefs.getElevenLabsKey().isEmpty())
                        .toString();
            } catch (Exception e) {
                return "{\"ok\":false}";
            }
        }

        @JavascriptInterface
        public String shareChatExport(String threadId, String mode) {
            try {
                JSONObject pkg = db.exportThreadPackage(threadId);
                if (!pkg.optBoolean("ok", false)) return "{\"ok\":false,\"error\":\"Thread not found\"}";
                JSONObject th = pkg.optJSONObject("thread");
                JSONArray msgs = pkg.optJSONArray("messages");
                String title = th != null ? th.optString("title", "JarvisOS Chat") : "JarvisOS Chat";
                String safeSlug = title.replaceAll("[^a-zA-Z0-9_-]+", "_");
                if (safeSlug.length() > 28) safeSlug = safeSlug.substring(0, 28);
                if (safeSlug.isEmpty()) safeSlug = "chat";

                // Compact transfer payload for deep links
                JSONArray slimMsgs = new JSONArray();
                int startIdx = msgs != null ? Math.max(0, msgs.length() - 20) : 0;
                if (msgs != null) {
                    for (int i = startIdx; i < msgs.length(); i++) {
                        JSONObject m = msgs.getJSONObject(i);
                        slimMsgs.put(new JSONObject()
                                .put("id", m.optString("id"))
                                .put("role", m.optString("role", "user"))
                                .put("content", m.optString("content", ""))
                                .put("provider_id", m.optString("provider_id", ""))
                                .put("model_id", m.optString("model_id", ""))
                                .put("created_at", m.optDouble("created_at", 0)));
                    }
                }
                JSONObject slimPkg = new JSONObject()
                        .put("ok", true)
                        .put("format", "jarvis_chat_v1")
                        .put("thread", th)
                        .put("messages", slimMsgs);
                String deepB64 = Base64.encodeToString(
                        slimPkg.toString().getBytes(StandardCharsets.UTF_8),
                        Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
                String deepUrl = deepB64.length() <= 3400
                        ? ("jarvisos://chat?d=" + deepB64)
                        : "https://jarvis-app-one-amber.vercel.app";

                String mNorm = mode == null ? "html" : mode.trim().toLowerCase(Locale.US);
                if ("copy_link".equals(mNorm)) {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("JarvisOS Chat Link", deepUrl));
                    return new JSONObject().put("ok", true).put("link", deepUrl).put("message", "Open-chat link copied!").toString();
                }

                if ("json".equals(mNorm)) {
                    File shareDir = new File(getFilesDir(), "shared_chats");
                    if (!shareDir.exists()) shareDir.mkdirs();
                    File outJson = new File(shareDir, safeSlug + ".jarvischat.json");
                    try (FileOutputStream fos = new FileOutputStream(outJson)) {
                        fos.write(pkg.toString(2).getBytes(StandardCharsets.UTF_8));
                    }
                    Uri uri = com.israil.jarvisos.media.JarvisMediaProvider.uriForWorkspaceFile(outJson.getAbsolutePath());
                    mainHandler.post(() -> {
                        Intent send = new Intent(Intent.ACTION_SEND);
                        send.setType("application/json");
                        send.putExtra(Intent.EXTRA_SUBJECT, "JarvisOS Chat: " + title);
                        send.putExtra(Intent.EXTRA_TEXT, "Open in JarvisOS (https://jarvis-app-one-amber.vercel.app) — tap the attached .jarvischat.json file.");
                        send.putExtra(Intent.EXTRA_STREAM, uri);
                        send.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(send, "Share JarvisOS Chat File"));
                    });
                    return new JSONObject().put("ok", true).put("path", outJson.getAbsolutePath()).toString();
                }

                if ("summary".equals(mNorm)) {
                    StringBuilder sb = new StringBuilder("JarvisOS Chat — ").append(title).append("\n\n");
                    if (msgs != null) {
                        for (int i = Math.max(0, msgs.length() - 10); i < msgs.length(); i++) {
                            JSONObject m = msgs.getJSONObject(i);
                            String r = "user".equals(m.optString("role")) ? "You" : "Jarvis";
                            String txt = m.optString("content", "").trim();
                            if (txt.length() > 360) txt = txt.substring(0, 360) + "...";
                            sb.append(r).append(": ").append(txt).append("\n\n");
                        }
                    }
                    sb.append("Download / Open JarvisOS: https://jarvis-app-one-amber.vercel.app\n");
                    if (deepUrl.startsWith("jarvisos://")) sb.append("Instant Import Link: ").append(deepUrl).append("\n");
                    final String textOut = sb.toString();
                    mainHandler.post(() -> {
                        Intent send = new Intent(Intent.ACTION_SEND);
                        send.setType("text/plain");
                        send.putExtra(Intent.EXTRA_SUBJECT, "JarvisOS: " + title);
                        send.putExtra(Intent.EXTRA_TEXT, textOut);
                        send.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(Intent.createChooser(send, "Share Chat Summary"));
                    });
                    return new JSONObject().put("ok", true).toString();
                }

                // Default: self-contained HTML Starry Night chat card
                StringBuilder html = new StringBuilder();
                html.append("<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>")
                    .append("<title>").append(android.text.TextUtils.htmlEncode(title)).append(" — JarvisOS</title>")
                    .append("<style>body{margin:0;padding:18px;background:#070B18;color:#F8FAFC;font-family:-apple-system,Segoe UI,Roboto,sans-serif;line-height:1.5}")
                    .append(".hdr{display:flex;justify-content:space-between;align-items:center;gap:12px;padding:14px 16px;border-radius:16px;background:#111936;border:1px solid rgba(56,189,248,.3);margin-bottom:16px}")
                    .append(".btn{display:inline-block;padding:9px 14px;border-radius:10px;background:linear-gradient(135deg,#6366F1,#06B6D4);color:#fff;text-decoration:none;font-weight:700;font-size:13px}")
                    .append(".msg{padding:12px 14px;border-radius:14px;margin-bottom:10px;white-space:pre-wrap;word-break:break-word}")
                    .append(".user{background:#1E293B;border:1px solid rgba(148,163,184,.25);margin-left:20px}")
                    .append(".assistant{background:#0F172A;border:1px solid rgba(99,102,241,.35);margin-right:16px}")
                    .append(".role{font-size:11px;font-weight:800;letter-spacing:.6px;text-transform:uppercase;color:#38BDF8;margin-bottom:4px}</style></head><body>")
                    .append("<div class='hdr'><div><div style='font-weight:800;font-size:17px'>").append(android.text.TextUtils.htmlEncode(title)).append("</div>")
                    .append("<div style='font-size:12px;color:#94A3B8'>Exported from JarvisOS v" + AgentNativeEngine.BRIDGE_VERSION + "</div></div>")
                    .append("<a class='btn' href='https://jarvis-app-one-amber.vercel.app'>Open / Get App</a></div>");
                if (msgs != null) {
                    for (int i = 0; i < msgs.length(); i++) {
                        JSONObject m = msgs.getJSONObject(i);
                        boolean isU = "user".equals(m.optString("role"));
                        html.append("<div class='msg ").append(isU ? "user" : "assistant").append("'>")
                            .append("<div class='role'>").append(isU ? "User" : "JarvisOS").append("</div>")
                            .append(android.text.TextUtils.htmlEncode(m.optString("content", ""))).append("</div>");
                    }
                }
                html.append("</body></html>");
                File shareDir = new File(getFilesDir(), "shared_chats");
                if (!shareDir.exists()) shareDir.mkdirs();
                File outHtml = new File(shareDir, "JarvisOS_" + safeSlug + ".html");
                try (FileOutputStream fos = new FileOutputStream(outHtml)) {
                    fos.write(html.toString().getBytes(StandardCharsets.UTF_8));
                }
                Uri uri = com.israil.jarvisos.media.JarvisMediaProvider.uriForWorkspaceFile(outHtml.getAbsolutePath());
                mainHandler.post(() -> {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/html");
                    send.putExtra(Intent.EXTRA_SUBJECT, "JarvisOS Chat: " + title);
                    send.putExtra(Intent.EXTRA_TEXT, "JarvisOS Chat (" + title + ") — Download APK / Open Portal: https://jarvis-app-one-amber.vercel.app");
                    send.putExtra(Intent.EXTRA_STREAM, uri);
                    send.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(send, "Share JarvisOS Chat"));
                });
                return new JSONObject().put("ok", true).put("path", outHtml.getAbsolutePath()).toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        @JavascriptInterface
        public void shareMediaOrFile(String pathOrUri) {
            if (pathOrUri == null || pathOrUri.trim().isEmpty()) return;
            mainHandler.post(() -> {
                try {
                    String s = pathOrUri.trim();
                    Uri uri = s.startsWith("content://") ? Uri.parse(s)
                            : com.israil.jarvisos.media.JarvisMediaProvider.uriForWorkspaceFile(s);
                    String mime = getContentResolver().getType(uri);
                    if (mime == null || mime.isEmpty()) mime = "*/*";
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType(mime);
                    i.putExtra(Intent.EXTRA_STREAM, uri);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, "Share via"));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Share failed: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public String exportArtifactToDownloads(String srcPath) {
            try {
                if (srcPath == null || srcPath.trim().isEmpty()) return "{\"ok\":false,\"error\":\"Empty path\"}";
                File src = new File(srcPath.trim());
                if (!src.isFile()) return "{\"ok\":false,\"error\":\"File not found\"}";
                File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (dl != null && !dl.exists()) dl.mkdirs();
                File dst = new File(dl, src.getName());
                if (!dst.getAbsolutePath().equals(src.getAbsolutePath())) {
                    try (java.io.FileInputStream fis = new java.io.FileInputStream(src);
                         FileOutputStream fos = new FileOutputStream(dst)) {
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
                    }
                }
                mainHandler.post(() -> Toast.makeText(MainActivity.this, "Saved to Downloads/" + dst.getName(), Toast.LENGTH_SHORT).show());
                return new JSONObject().put("ok", true).put("path", dst.getAbsolutePath()).toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        @JavascriptInterface
        public String getSocialStateJson() {
            try {
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("insta_repo_installed", "1".equals(db.getSetting("insta_repo_installed", "0")));
                out.put("insta_repo_url", JarvisSocialEngine.INSTA_GITHUB_REPO);
                out.put("ig_connected", "1".equals(db.getSetting("ig_connected", "0"))
                        || !db.getSecret("ig_sessionid").isEmpty()
                        || (!db.getSecret("ig_username").isEmpty() && !db.getSecret("ig_password").isEmpty()));
                out.put("ig_username", db.getSetting("ig_username_display", db.getSecret("ig_username")));
                String gTok = db.getSecret("oauth_token:google_oauth");
                String gSc = db.getSecret("oauth_scopes:google_oauth");
                out.put("yt_connected", !gTok.isEmpty() && (gSc.isEmpty() || gSc.contains("youtube.upload")));
                out.put("google_connected", !gTok.isEmpty());
                out.put("schedule_enabled", "1".equals(db.getSetting("social_schedule_enabled", "0")));
                out.put("schedule_time", db.getSetting("social_schedule_time", "19:00"));
                out.put("default_platforms", db.getSetting("social_default_platforms", "instagram,youtube"));
                out.put("next_alarm", db.getSetting("social_next_alarm", ""));
                out.put("upload_providers", JarvisSocialEngine.getUploadProvidersJson(MainActivity.this, db));
                out.put("stats", db.getSocialStatsJson());
                out.put("queue", db.listSocialQueue("all", 250));
                return out.toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"queue\":[]}";
            }
        }

        @JavascriptInterface
        public void installInstaRepoAsync() {
            new Thread(() -> {
                JarvisRuntimeHost.get(MainActivity.this).acquireWorkLocks();
                try {
                    JSONObject res = JarvisSocialEngine.installInstaRepo(MainActivity.this, db, engine);
                    final String rs = res.toString();
                    mainHandler.post(() -> {
                        uiWeb.evaluateJavascript("window.onInstaRepoInstalled && window.onInstaRepoInstalled(" + rs + ");", null);
                        uiWeb.evaluateJavascript("window.onSocialStateUpdated && window.onSocialStateUpdated();", null);
                    });
                } finally {
                    JarvisRuntimeHost.get(MainActivity.this).releaseWorkLocks();
                }
            }).start();
        }

        @JavascriptInterface
        public void saveInstagramAuthAsync(String username, String password, String sessionId) {
            saveInstagramAuthAsync(username, password, sessionId, "");
        }

        @JavascriptInterface
        public void saveInstagramAuthAsync(String username, String password, String sessionId, String verificationCode) {
            new Thread(() -> {
                JSONObject res = JarvisSocialEngine.saveAndVerifyIgAuth(db, engine, username, password, sessionId, verificationCode);
                final String rs = res.toString();
                mainHandler.post(() -> {
                    uiWeb.evaluateJavascript("window.onIgAuthSaved && window.onIgAuthSaved(" + rs + ");", null);
                    uiWeb.evaluateJavascript("window.onSocialStateUpdated && window.onSocialStateUpdated();", null);
                });
            }).start();
        }

        @JavascriptInterface
        public void generateVideoForChatAsync(String prompt, String refUrl, int aspect, int durationSec) {
            new Thread(() -> {
                JarvisRuntimeHost host = JarvisRuntimeHost.get(MainActivity.this);
                host.beginBackgroundJob("JarvisOS Video Studio", "Cloning reference style & rendering HD MP4...");
                try {
                    JSONObject res = JarvisSocialEngine.renderSingleStyledVideo(
                            MainActivity.this, db, engine, prompt, refUrl, aspect, durationSec);
                    final String rs = res.toString();
                    mainHandler.post(() -> uiWeb.evaluateJavascript(
                            "window.onVideoGeneratedForChat && window.onVideoGeneratedForChat(" + rs + ");", null));
                } catch (Exception e) {
                    final String err = "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
                    mainHandler.post(() -> uiWeb.evaluateJavascript(
                            "window.onVideoGeneratedForChat && window.onVideoGeneratedForChat(" + err + ");", null));
                } finally {
                    host.endBackgroundJob("Ready");
                }
            }).start();
        }

        @JavascriptInterface
        public void generateSocialBatchAsync(String topic, String refUrl, int count, String dailyTime,
                                             String platforms, int aspect, int durationSec) {
            new Thread(() -> {
                JarvisRuntimeHost host = JarvisRuntimeHost.get(MainActivity.this);
                host.beginBackgroundJob("JarvisOS 100x Scheduler", "Creating " + count + "-day video campaign...");
                try {
                    JSONObject res = JarvisSocialEngine.generateAndScheduleBatch(
                            MainActivity.this, db, engine, topic, refUrl, count, dailyTime, platforms, aspect, durationSec, true,
                            (done, total, msg) -> {
                                try {
                                    String p = new JSONObject().put("done", done).put("total", total).put("message", msg).toString();
                                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onSocialBatchProgress && window.onSocialBatchProgress(" + p + ");", null));
                                } catch (Exception ignored) {}
                            });
                    final String rs = res.toString();
                    mainHandler.post(() -> {
                        uiWeb.evaluateJavascript("window.onSocialBatchReady && window.onSocialBatchReady(" + rs + ");", null);
                        uiWeb.evaluateJavascript("window.onSocialStateUpdated && window.onSocialStateUpdated();", null);
                    });
                } catch (Exception e) {
                    final String err = "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onSocialBatchReady && window.onSocialBatchReady(" + err + ");", null));
                } finally {
                    host.endBackgroundJob("Daily campaign scheduled");
                }
            }).start();
        }

        @JavascriptInterface
        public void triggerSocialUploadNowAsync(String postId) {
            new Thread(() -> {
                JarvisRuntimeHost host = JarvisRuntimeHost.get(MainActivity.this);
                host.beginBackgroundJob("JarvisOS Social Upload", "Uploading video to Instagram & YouTube...");
                try {
                    JSONObject res = JarvisSocialEngine.runPostNow(MainActivity.this, db, engine, postId);
                    final String rs = res.toString();
                    mainHandler.post(() -> {
                        uiWeb.evaluateJavascript("window.onSocialUploadDone && window.onSocialUploadDone(" + rs + ");", null);
                        uiWeb.evaluateJavascript("window.onSocialStateUpdated && window.onSocialStateUpdated();", null);
                    });
                } catch (Exception e) {
                    final String err = "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onSocialUploadDone && window.onSocialUploadDone(" + err + ");", null));
                } finally {
                    host.endBackgroundJob("Ready");
                }
            }).start();
        }

        @JavascriptInterface
        public void runDueSocialPostsAsync() {
            new Thread(() -> {
                JarvisRuntimeHost host = JarvisRuntimeHost.get(MainActivity.this);
                host.beginBackgroundJob("JarvisOS Social Auto", "Running scheduled uploads...");
                try {
                    JSONObject res = JarvisSocialEngine.runDueTodayPosts(MainActivity.this, db, engine);
                    final String rs = res.toString();
                    mainHandler.post(() -> {
                        uiWeb.evaluateJavascript("window.onSocialUploadDone && window.onSocialUploadDone(" + rs + ");", null);
                        uiWeb.evaluateJavascript("window.onSocialStateUpdated && window.onSocialStateUpdated();", null);
                    });
                } catch (Exception e) {
                    final String err = "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onSocialUploadDone && window.onSocialUploadDone(" + err + ");", null));
                } finally {
                    host.endBackgroundJob("Ready");
                }
            }).start();
        }

        @JavascriptInterface
        public void deleteSocialPost(String postId) {
            db.deleteSocialPost(postId);
            dispatchSocialUpdatedToUi();
        }

        @JavascriptInterface
        public void clearSocialQueue(String filterStatus) {
            db.clearSocialQueue(filterStatus);
            JarvisDailyReceiver.rescheduleDailyAlarm(MainActivity.this, db);
            dispatchSocialUpdatedToUi();
        }

        @JavascriptInterface
        public void saveSocialScheduleSettings(boolean enabled, String dailyTime, String platforms) {
            db.setSetting("social_schedule_enabled", enabled ? "1" : "0");
            if (dailyTime != null && !dailyTime.isEmpty()) db.setSetting("social_schedule_time", dailyTime.trim());
            if (platforms != null && !platforms.isEmpty()) db.setSetting("social_default_platforms", platforms.trim());
            JarvisDailyReceiver.rescheduleDailyAlarm(MainActivity.this, db);
            JarvisDailyReceiver.scheduleWaitingNetUploadJobIfNeeded(MainActivity.this, db);
            dispatchSocialUpdatedToUi();
        }

        @JavascriptInterface
        public void runSwarmTaskAsync(String task, int count, String rolesJson) {
            new Thread(() -> {
                JarvisRuntimeHost host = JarvisRuntimeHost.get(MainActivity.this);
                int c = Math.max(1, Math.min(10, count <= 0 ? 10 : count));
                host.beginBackgroundJob("JarvisOS 3D Swarm", "Running " + c + " agents in parallel...");
                try {
                    JSONArray roles = new JSONArray(rolesJson == null || rolesJson.trim().isEmpty() ? "[]" : rolesJson);
                    String res = engine.executeSpawnSwarm(task, c, roles, "", payload -> {
                        final String ps = payload.toString();
                        mainHandler.post(() -> uiWeb.evaluateJavascript("window.onSwarmUpdate && window.onSwarmUpdate(" + ps + ");", null));
                    });
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onSwarmDone && window.onSwarmDone(" + res + ");", null));
                } catch (Exception e) {
                    final String err = "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onSwarmDone && window.onSwarmDone(" + err + ");", null));
                } finally {
                    host.endBackgroundJob("Swarm ready");
                }
            }).start();
        }

        @JavascriptInterface
        public void talkSwarmAgentAsync(String agentId, String role, String message) {
            new Thread(() -> {
                String res = engine.talkSwarmAgentJson(agentId, role, message);
                mainHandler.post(() -> uiWeb.evaluateJavascript("window.onSwarmAgentReply && window.onSwarmAgentReply(" + res + ");", null));
            }).start();
        }

        @JavascriptInterface
        public String editSocialPost(String postId, String fieldsJson) {
            try {
                JSONObject fields = new JSONObject(fieldsJson == null || fieldsJson.isEmpty() ? "{}" : fieldsJson);
                JSONObject res = db.editSocialPostJson(postId, fields);
                JarvisDailyReceiver.rescheduleDailyAlarm(MainActivity.this, db);
                JarvisDailyReceiver.scheduleWaitingNetUploadJobIfNeeded(MainActivity.this, db);
                dispatchSocialUpdatedToUi();
                return res.toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        @JavascriptInterface
        public String bulkUpdateSocialPosts(String filterStatus, String fieldsJson) {
            try {
                JSONObject fields = new JSONObject(fieldsJson == null || fieldsJson.isEmpty() ? "{}" : fieldsJson);
                int cnt = db.bulkUpdateSocialPosts(filterStatus, fields);
                JarvisDailyReceiver.rescheduleDailyAlarm(MainActivity.this, db);
                JarvisDailyReceiver.scheduleWaitingNetUploadJobIfNeeded(MainActivity.this, db);
                dispatchSocialUpdatedToUi();
                return new JSONObject().put("ok", true).put("updated_count", cnt).toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        @JavascriptInterface
        public String spreadSocialDraftsDaily(String startDate, String dailyTime, String platforms) {
            try {
                int cnt = db.bulkSpreadSocialPosts("", startDate, dailyTime, platforms);
                if (cnt > 0) db.setSetting("social_schedule_enabled", "1");
                JarvisDailyReceiver.rescheduleDailyAlarm(MainActivity.this, db);
                dispatchSocialUpdatedToUi();
                return new JSONObject().put("ok", true).put("spread_count", cnt).put("stats", db.getSocialStatsJson()).toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        @JavascriptInterface
        public void regenerateSocialVideoAsync(String postId, String promptOverride, String voicePersona, String videoEngine) {
            new Thread(() -> {
                JarvisRuntimeHost host = JarvisRuntimeHost.get(MainActivity.this);
                host.beginBackgroundJob("JarvisOS Video Studio", "Re-rendering Studio video...");
                try {
                    JSONObject cur = db.getSocialPost(postId);
                    if (cur == null) throw new IllegalStateException("Post not found");
                    String topic = (promptOverride != null && !promptOverride.trim().isEmpty())
                            ? promptOverride.trim() : cur.optString("topic", cur.optString("title", "JarvisOS Short"));
                    String prevVp = db.getSetting("video_provider", "html_motion");
                    JarvisSocialEngine.applyVoiceAndVideoOverrides(db, voicePersona, videoEngine, topic);
                    JSONObject rr = JarvisSocialEngine.renderSingleStyledVideo(MainActivity.this, db, engine, topic,
                            cur.optString("source_ref", ""), cur.optInt("aspect", 0), cur.optInt("duration_sec", 16), "", "", false);
                    db.setSetting("video_provider", prevVp);
                    if (rr.optBoolean("ok", false)) {
                        android.content.ContentValues cv = new android.content.ContentValues();
                        cv.put("video_path", rr.optString("video_path", ""));
                        cv.put("video_uri", rr.optString("video_uri", ""));
                        cv.put("thumb_uri", rr.optString("thumb_uri", ""));
                        cv.put("topic", topic);
                        if (!rr.optString("title", "").isEmpty() && promptOverride != null && !promptOverride.trim().isEmpty()) {
                            cv.put("title", rr.optString("title"));
                        }
                        if (!rr.optString("caption", "").isEmpty()) cv.put("caption", rr.optString("caption"));
                        cv.put("status", cur.optString("scheduled_date", "").trim().isEmpty() ? "DRAFT" : "RENDERED");
                        db.updateSocialPost(postId, cv);
                    }
                    final String rs = rr.toString();
                    mainHandler.post(() -> {
                        uiWeb.evaluateJavascript("window.onSocialBatchReady && window.onSocialBatchReady(" + rs + ");", null);
                        uiWeb.evaluateJavascript("window.onSocialStateUpdated && window.onSocialStateUpdated();", null);
                    });
                } catch (Exception e) {
                    final String err = "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
                    mainHandler.post(() -> uiWeb.evaluateJavascript("window.onSocialUploadDone && window.onSocialUploadDone(" + err + ");", null));
                } finally {
                    host.endBackgroundJob("Ready");
                }
            }).start();
        }

        @JavascriptInterface
        public void openProviderBrowserSignIn(String providerId) {
            if (geckoBrowser == null) return;
            String p = providerId == null ? "" : providerId.trim().toLowerCase(java.util.Locale.US);
            String targetUrl = "https://studio.youtube.com/";
            if ("instagram".equals(p) || "ig".equals(p)) targetUrl = "https://www.instagram.com/accounts/login/";
            else if ("facebook".equals(p) || "fb".equals(p)) targetUrl = "https://www.facebook.com/";
            else if ("google_flow".equals(p) || "flow".equals(p)) targetUrl = "https://labs.google/fx/tools/flow";
            geckoBrowser.showVisibleBrowser(true, targetUrl);
            mainHandler.post(() -> Toast.makeText(MainActivity.this,
                    "Sign in inside Jarvis Browser, then close browser or tap Sync Cookies in Studio.", Toast.LENGTH_LONG).show());
        }

        @JavascriptInterface
        public String syncBrowserProviderCookies(String providerId) {
            try {
                if (geckoBrowser == null) return "{\"ok\":false,\"error\":\"Browser engine unavailable\"}";
                JSONObject res = geckoBrowser.dumpAndPersistCookiesForUrl("");
                if (GeckoBrowserEngine.hasCookieInVault(db, "instagram.com", "sessionid")) {
                    String raw = db.getSecret("gecko_cookies_vault");
                    JSONObject vo = new JSONObject(raw);
                    JSONArray names = vo.names();
                    if (names != null) {
                        for (int i = 0; i < names.length(); i++) {
                            String dom = names.getString(i);
                            if (dom.toLowerCase(java.util.Locale.US).contains("instagram.com")) {
                                for (String part : vo.optString(dom, "").split(";")) {
                                    String tr = part.trim();
                                    if (tr.startsWith("sessionid=") && tr.length() > 14) {
                                        db.setSecret("ig_sessionid", tr.substring("sessionid=".length()).trim());
                                        db.setSetting("ig_connected", "1");
                                        break;
                                    }
                                }
                            }
                        }
                    }
                }
                dispatchSocialUpdatedToUi();
                return res.toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }
    }

    private void updateBackgroundWorkNotification(String title, String body) {
        try {
            Intent i = new Intent(this, JarvisFloatingService.class);
            i.setAction(JarvisFloatingService.ACTION_TASK_STATUS);
            i.putExtra("title", title);
            i.putExtra("body", body);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Exception ignored) {}
    }

    private void launchTerminalAppForBridge() {
        try {
            Intent li = getPackageManager().getLaunchIntentForPackage("com.termux");
            if (li != null) {
                li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(li);
                return;
            }
        } catch (Exception ignored) {}
        mainHandler.post(() -> Toast.makeText(MainActivity.this,
                "Install Termux (F-Droid) or use Native AGY in-app so AntiGem stays isolated.", Toast.LENGTH_LONG).show());
    }

    private String prepareTermuxConnectInstaller() throws Exception {
        return prepareTermuxConnectInstaller(true);
    }

    private String prepareTermuxConnectInstaller(boolean includeAgy) throws Exception {
        String bridgePy;
        try (InputStream is = getAssets().open("bridge/jarvis_bridge.py")) {
            byte[] buf = is.readAllBytes();
            bridgePy = new String(buf, StandardCharsets.UTF_8);
        }
        String bridgeB64 = Base64.encodeToString(bridgePy.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        String agyBlock = includeAgy
                ? "if ! command -v agy >/dev/null 2>&1 && [ ! -x \"$HOME/.local/bin/agy\" ]; then\n"
                  + "  echo '[JarvisOS] Installing Antigravity CLI (agy) — timeout 600s...'\n"
                  + "  curl -fSL --connect-timeout 20 --max-time 600 https://antigravity.google/cli/install.sh | bash || true\n"
                  + "fi\n"
                : "";
        String script = "#!/bin/bash\n"
                + "set -e\n"
                + "if [[ \"${HOME:-}\" == *\"ai.antigem\"* ]]; then\n"
                + "  echo '[JarvisOS] Detected AntiGem environment! Do NOT run JarvisOS bridge inside AntiGem or they will collide.'\n"
                + "  echo '[JarvisOS] Paste this command inside Termux (com.termux) OR use Install Native agy inside JarvisOS!'\n"
                + "  exit 1\n"
                + "fi\n"
                + "echo '[JarvisOS] Isolated Termux Setup on Port 18775 (python + git + nodejs + ffmpeg + bridge" + (includeAgy ? " + agy" : "") + ")...'\n"
                + "mkdir -p \"$HOME/.jarvis-bridge\" \"$HOME/.termux\" \"$HOME/.termux/boot\" \"$HOME/.local/bin\"\n"
                + "printf '%s' '" + bridgeB64 + "' | base64 -d > \"$HOME/.jarvis-bridge/bridge.py\"\n"
                + "if command -v pkg >/dev/null 2>&1; then\n"
                + "  PKG_NEED=\"\"\n"
                + "  command -v python3 >/dev/null 2>&1 || PKG_NEED=\"$PKG_NEED python\"\n"
                + "  command -v git >/dev/null 2>&1 || PKG_NEED=\"$PKG_NEED git\"\n"
                + "  command -v node >/dev/null 2>&1 || PKG_NEED=\"$PKG_NEED nodejs\"\n"
                + "  command -v ffmpeg >/dev/null 2>&1 || PKG_NEED=\"$PKG_NEED ffmpeg\"\n"
                + "  command -v curl >/dev/null 2>&1 || PKG_NEED=\"$PKG_NEED curl\"\n"
                + "  command -v openssl >/dev/null 2>&1 || PKG_NEED=\"$PKG_NEED openssl\"\n"
                + "  if [ -n \"$PKG_NEED\" ]; then pkg update -y >/dev/null 2>&1 || true; pkg install -y $PKG_NEED; fi\n"
                + "fi\n"
                + "if command -v pip3 >/dev/null 2>&1 || command -v pip >/dev/null 2>&1; then\n"
                + "  (pip3 install -q pillow edge-tts 2>/dev/null || pip install -q pillow edge-tts 2>/dev/null || true)\n"
                + "fi\n"
                + agyBlock
                + "if [ -d \"$HOME/projects/jarvis-os/core\" ]; then\n"
                + "  START_CMD='cd ~/projects/jarvis-os && setsid nohup env PYTHONPATH=core python3 -u -m jarvis_os_core.cli serve --port 18775 </dev/null >\"$HOME/.jarvis-bridge/bridge.log\" 2>&1 &'\n"
                + "else\n"
                + "  START_CMD='setsid nohup python3 -u ~/.jarvis-bridge/bridge.py --port 18775 </dev/null >\"$HOME/.jarvis-bridge/bridge.log\" 2>&1 &'\n"
                + "fi\n"
                + "cat > \"$HOME/.jarvis-bridge/start.sh\" << EOF_START\n"
                + "#!/bin/bash\n"
                + "U=\\$(cat \"$HOME/.jarvis-bridge/url\" 2>/dev/null || echo \"http://127.0.0.1:18775\")\n"
                + "curl -fsS \"\\$U/api/health\" 2>/dev/null | grep -qi jarvis && exit 0\n"
                + "command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock || true\n"
                + "$START_CMD\n"
                + "EOF_START\n"
                + "chmod +x \"$HOME/.jarvis-bridge/start.sh\" \"$HOME/.jarvis-bridge/bridge.py\"\n"
                + "cp \"$HOME/.jarvis-bridge/start.sh\" \"$HOME/.termux/boot/jarvis-bridge.sh\" 2>/dev/null || true\n"
                + "chmod +x \"$HOME/.termux/boot/jarvis-bridge.sh\" 2>/dev/null || true\n"
                + "if [ -f \"$HOME/.termux/termux.properties\" ]; then\n"
                + "  grep -q 'allow-external-apps' \"$HOME/.termux/termux.properties\" || printf '\\nallow-external-apps = true\\n' >> \"$HOME/.termux/termux.properties\"\n"
                + "  sed -i 's/^# *allow-external-apps.*/allow-external-apps = true/' \"$HOME/.termux/termux.properties\" 2>/dev/null || true\n"
                + "else\n"
                + "  printf 'allow-external-apps = true\\n' > \"$HOME/.termux/termux.properties\"\n"
                + "fi\n"
                + "command -v termux-reload-settings >/dev/null 2>&1 && termux-reload-settings || true\n"
                + "for rc in \"$HOME/.bashrc\" \"$HOME/.zshrc\" \"$HOME/.profile\"; do\n"
                + "  touch \"$rc\" 2>/dev/null || continue\n"
                + "  grep -q 'jarvis-bridge/start.sh' \"$rc\" 2>/dev/null || printf '\\n[ -x \"$HOME/.jarvis-bridge/start.sh\" ] && \"$HOME/.jarvis-bridge/start.sh\"\\n' >> \"$rc\"\n"
                + "done\n"
                + "\"$HOME/.jarvis-bridge/start.sh\"\n"
                + "OK_URL=\"\"\n"
                + "for _i in 1 2 3 4 5 6 7 8 9 10; do\n"
                + "  U=$(cat \"$HOME/.jarvis-bridge/url\" 2>/dev/null || echo \"http://127.0.0.1:18775\")\n"
                + "  if curl -fsS \"$U/api/health\" 2>/dev/null | grep -qi jarvis; then OK_URL=\"$U\"; break; fi\n"
                + "  sleep 0.5\n"
                + "done\n"
                + "if [ -n \"$OK_URL\" ]; then\n"
                + "  echo \"[JarvisOS] Connected on $OK_URL ! Return to JarvisOS now.\"\n"
                + "else\n"
                + "  echo \"[JarvisOS] Bridge failed to start. Log:\"\n"
                + "  cat \"$HOME/.jarvis-bridge/bridge.log\" 2>/dev/null || true\n"
                + "  exit 1\n"
                + "fi\n";

        try {
            File dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dlDir != null && (dlDir.exists() || dlDir.mkdirs())) {
                File outSh = new File(dlDir, "jarvis-termux-connect.sh");
                try (FileOutputStream fos = new FileOutputStream(outSh)) {
                    fos.write(script.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Exception ignored) {}

        try {
            if (activeBridgeSetupSocket != null && !activeBridgeSetupSocket.isClosed()) {
                activeBridgeSetupSocket.close();
            }
        } catch (Exception ignored) {}

        final String finalScript = script;
        new Thread(() -> {
            try (java.net.ServerSocket ss = new java.net.ServerSocket(48124, 4, java.net.InetAddress.getByName("127.0.0.1"))) {
                activeBridgeSetupSocket = ss;
                ss.setSoTimeout(180000);
                long deadline = System.currentTimeMillis() + 180000L;
                while (System.currentTimeMillis() < deadline && !ss.isClosed()) {
                    java.net.Socket s = ss.accept();
                    new Thread(() -> {
                        try {
                            java.io.InputStream sis = s.getInputStream();
                            byte[] tmp = new byte[1024];
                            sis.read(tmp);
                            java.io.OutputStream os = s.getOutputStream();
                            byte[] body = finalScript.getBytes(StandardCharsets.UTF_8);
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: "
                                    + body.length + "\r\nConnection: close\r\n\r\n";
                            os.write(hdr.getBytes(StandardCharsets.UTF_8));
                            os.write(body);
                            os.flush();
                            s.close();
                        } catch (Exception ignored) {}
                    }).start();
                }
            } catch (Exception ignored) {}
        }, "jarvis-setup-httpd").start();

        return "(curl -fsSL http://127.0.0.1:48124/connect.sh || cat /sdcard/Download/jarvis-termux-connect.sh) | bash";
    }

    @Override
    protected void onPause() {
        if (adsManager != null) adsManager.pauseBanner();
        super.onPause();
    }

    private void startLocalMediaServer() {
        if (localMediaPort > 0 && activeMediaSocket != null && !activeMediaSocket.isClosed()) return;
        new Thread(() -> {
            try {
                java.net.ServerSocket ss = new java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"));
                activeMediaSocket = ss;
                localMediaPort = ss.getLocalPort();
                while (!ss.isClosed()) {
                    final java.net.Socket sock = ss.accept();
                    new Thread(() -> handleMediaSocket(sock), "jarvis-media-req").start();
                }
            } catch (Exception ignored) {}
        }, "jarvis-media-srv").start();
    }

    private String handleBuiltinMcpRpc(JSONObject body) {
        try {
            Object rpcId = body.opt("id");
            String meth = body.optString("method", "");
            JSONObject params = body.optJSONObject("params");
            if (params == null) params = new JSONObject();
            if ("initialize".equals(meth)) {
                return new JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", rpcId != null ? rpcId : JSONObject.NULL)
                        .put("result", new JSONObject()
                                .put("protocolVersion", "2024-11-05")
                                .put("capabilities", new JSONObject().put("tools", new JSONObject().put("listChanged", true)))
                                .put("serverInfo", new JSONObject().put("name", "jarvis_os").put("version", AgentNativeEngine.BRIDGE_VERSION)))
                        .toString();
            }
            if ("notifications/initialized".equals(meth)) {
                return new JSONObject().put("jsonrpc", "2.0").put("id", rpcId != null ? rpcId : JSONObject.NULL).put("result", new JSONObject()).toString();
            }
            if ("tools/list".equals(meth)) {
                String[][] defs = {
                        {"jarvis_mcp_search", "Search JarvisOS MCP servers (Ootto, Meta, IG, FB, fal, Canva, GitHub)."},
                        {"jarvis_mcp_call", "Invoke ANY MCP server by ID or name."},
                        {"jarvis_use_skill_plugin", "Search, auto-match & load Skills, Plugins & Agents."},
                        {"jarvis_create_video", "Render motion-graphics, documentary or AI video MP4."},
                        {"jarvis_social_campaign", "Manage Jarvis Studio queue, batch reels & auto-scheduling."},
                        {"jarvis_platform_action", "Connect or execute social & creator platform actions."},
                        {"jarvis_remove_watermark", "Remove company watermarks/logos from video path or URL."},
                        {"jarvis_browser_action", "Control JarvisOS Brain+Eyes GeckoView browser invisibly."}
                };
                JSONArray tools = new JSONArray();
                for (String[] d : defs) {
                    tools.put(new JSONObject().put("name", d[0]).put("description", d[1])
                            .put("inputSchema", new JSONObject().put("type", "object").put("properties", new JSONObject())));
                }
                return new JSONObject().put("jsonrpc", "2.0").put("id", rpcId != null ? rpcId : JSONObject.NULL)
                        .put("result", new JSONObject().put("tools", tools)).toString();
            }
            if ("tools/call".equals(meth)) {
                String tName = params.optString("name", "");
                JSONObject tArgs = params.optJSONObject("arguments");
                String outStr = engine != null
                        ? engine.executeBridgeMcpTool(tName, tArgs != null ? tArgs : new JSONObject())
                        : "{\"ok\":false,\"error\":\"Engine unavailable\"}";
                boolean isErr = false;
                try { isErr = !new JSONObject(outStr).optBoolean("ok", true); } catch (Exception ignored) {}
                JSONArray content = new JSONArray().put(new JSONObject().put("type", "text").put("text", outStr));
                return new JSONObject().put("jsonrpc", "2.0").put("id", rpcId != null ? rpcId : JSONObject.NULL)
                        .put("result", new JSONObject().put("content", content).put("isError", isErr)).toString();
            }
            return new JSONObject().put("jsonrpc", "2.0").put("id", rpcId != null ? rpcId : JSONObject.NULL)
                    .put("error", new JSONObject().put("code", -32601).put("message", "Unsupported MCP method: " + meth)).toString();
        } catch (Exception e) {
            return "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32000,\"message\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}}";
        }
    }

    private void handleMediaSocket(java.net.Socket sock) {
        try (java.net.Socket s = sock) {
            s.setSoTimeout(15000);
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            String reqLine = br.readLine();
            if (reqLine == null || reqLine.isEmpty()) return;
            if (reqLine.startsWith("GET /api/health")) {
                String hTmp;
                while ((hTmp = br.readLine()) != null && !hTmp.isEmpty()) {}
                byte[] hb = ("{\"ok\":true,\"app\":\"jarvis-builtin-bridge\",\"env\":\"jarvis_builtin\",\"bridge_version\":\"" + AgentNativeEngine.BRIDGE_VERSION + "\"}").getBytes(StandardCharsets.UTF_8);
                String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " + hb.length + "\r\nConnection: close\r\n\r\n";
                sock.getOutputStream().write(hdr.getBytes(StandardCharsets.UTF_8));
                sock.getOutputStream().write(hb);
                return;
            }
            if (reqLine.startsWith("POST /api/browser/action") || reqLine.startsWith("POST /mcp")) {
                boolean isMcp = reqLine.startsWith("POST /mcp");
                int contentLen = 0;
                String authTok = "";
                String hLine;
                while ((hLine = br.readLine()) != null && !hLine.isEmpty()) {
                    String hl = hLine.toLowerCase(Locale.US);
                    if (hl.startsWith("content-length:")) {
                        try { contentLen = Integer.parseInt(hLine.substring(15).trim()); } catch (Exception ignored) {}
                    } else if (hl.startsWith("x-jarvis-token:")) {
                        authTok = hLine.substring(15).trim();
                    }
                }
                if (!isMcp && !localBrowserRpcToken.equals(authTok)) {
                    sock.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 26\r\n\r\n{\"ok\":false,\"error\":\"403\"}".getBytes("UTF-8"));
                    return;
                }
                char[] cbuf = new char[Math.min(131072, Math.max(0, contentLen))];
                int readN = 0;
                while (readN < cbuf.length) {
                    int r = br.read(cbuf, readN, cbuf.length - readN);
                    if (r <= 0) break;
                    readN += r;
                }
                String bodyStr = new String(cbuf, 0, readN);
                JSONObject reqJson = bodyStr.isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                String outJson;
                if (isMcp) {
                    outJson = handleBuiltinMcpRpc(reqJson);
                } else {
                    outJson = runBrowserAction(
                            reqJson.optString("op", "snapshot"),
                            reqJson.optString("url", ""),
                            reqJson.optString("ref", ""),
                            reqJson.optString("text", ""),
                            reqJson.optString("script", "")
                    );
                }
                byte[] outBytes = outJson.getBytes("UTF-8");
                String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " + outBytes.length + "\r\nConnection: close\r\n\r\n";
                sock.getOutputStream().write(hdr.getBytes("UTF-8"));
                sock.getOutputStream().write(outBytes);
                return;
            }
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.US);
            String rawTarget = parts[1];
            String rangeHdr = "";
            String line;
            while ((line = br.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase(Locale.US).startsWith("range:")) {
                    rangeHdr = line.substring(6).trim();
                }
            }
            java.io.OutputStream os = s.getOutputStream();
            if ("OPTIONS".equals(method)) {
                os.write("HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                os.flush();
                return;
            }
            Uri u = Uri.parse("http://127.0.0.1" + rawTarget);
            String p = u.getQueryParameter("p");
            File f = p != null ? new File(p).getCanonicalFile() : null;
            boolean allowed = false;
            if (f != null && f.isFile()) {
                String fp = f.getPath();
                String ext = Environment.getExternalStorageDirectory() != null ? Environment.getExternalStorageDirectory().getCanonicalPath() : "";
                allowed = fp.startsWith(getFilesDir().getCanonicalPath())
                        || fp.startsWith(getCacheDir().getCanonicalPath())
                        || (!ext.isEmpty() && fp.startsWith(ext))
                        || fp.startsWith("/sdcard/");
            }
            if (!allowed || f == null) {
                os.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                os.flush();
                return;
            }
            long total = f.length();
            long start = 0, end = Math.max(0L, total - 1L);
            boolean partial = false;
            if (rangeHdr.toLowerCase(Locale.US).startsWith("bytes=") && total > 0) {
                String spec = rangeHdr.substring(6).split(",")[0].trim();
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String sStart = spec.substring(0, dash).trim();
                    String sEnd = spec.substring(dash + 1).trim();
                    try {
                        if (!sStart.isEmpty() && !sEnd.isEmpty()) {
                            start = Long.parseLong(sStart);
                            end = Long.parseLong(sEnd);
                        } else if (!sStart.isEmpty()) {
                            start = Long.parseLong(sStart);
                        } else if (!sEnd.isEmpty()) {
                            start = Math.max(0L, total - Long.parseLong(sEnd));
                        }
                        start = Math.max(0L, Math.min(start, total - 1L));
                        end = Math.max(start, Math.min(end, total - 1L));
                        partial = true;
                    } catch (Exception ignored) {}
                }
            }
            long len = total > 0 ? (end - start + 1L) : 0L;
            String lowN = f.getName().toLowerCase(Locale.US);
            String ctype = lowN.endsWith(".mp4") || lowN.endsWith(".mov") || lowN.endsWith(".m4v") ? "video/mp4"
                    : lowN.endsWith(".webm") ? "video/webm"
                    : lowN.endsWith(".mp3") ? "audio/mpeg"
                    : lowN.endsWith(".wav") ? "audio/wav"
                    : lowN.endsWith(".png") ? "image/png"
                    : (lowN.endsWith(".jpg") || lowN.endsWith(".jpeg")) ? "image/jpeg"
                    : lowN.endsWith(".webp") ? "image/webp"
                    : "application/octet-stream";
            StringBuilder hdr = new StringBuilder();
            hdr.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n")
               .append("Content-Type: ").append(ctype).append("\r\n")
               .append("Accept-Ranges: bytes\r\n")
               .append("Access-Control-Allow-Origin: *\r\n")
               .append("Connection: close\r\n");
            if (partial) {
                hdr.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(total).append("\r\n");
            }
            hdr.append("Content-Length: ").append(len).append("\r\n\r\n");
            os.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
            if (!"HEAD".equals(method) && len > 0) {
                try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                    raf.seek(start);
                    byte[] buf = new byte[32768];
                    long rem = len;
                    while (rem > 0) {
                        int n = raf.read(buf, 0, (int) Math.min(buf.length, rem));
                        if (n <= 0) break;
                        os.write(buf, 0, n);
                        rem -= n;
                    }
                }
            }
            os.flush();
        } catch (Exception ignored) {}
    }

    @Override
    protected void onDestroy() {
        try { if (companionOAuthReceiver != null) unregisterReceiver(companionOAuthReceiver); } catch (Exception ignored) {}
        if (adsManager != null) adsManager.destroy();
        // Keep ptyManager & runtime engine alive across Recents / Activity teardown unless explicitly finishing with zero active work
        if (isFinishing() && !JarvisRuntimeHost.get(this).isGenerating()) {
            try { if (activeLoopbackSocket != null) activeLoopbackSocket.close(); } catch (Exception ignored) {}
            try { if (activeBridgeSetupSocket != null) activeBridgeSetupSocket.close(); } catch (Exception ignored) {}
            try { if (activeMediaSocket != null) activeMediaSocket.close(); } catch (Exception ignored) {}
        }
        if (tts != null) tts.shutdown();
        if (sr != null) sr.destroy();
        super.onDestroy();
    }
}
