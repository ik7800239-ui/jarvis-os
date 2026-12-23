package com.israil.jarvisos;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.gms.ads.identifier.AdvertisingIdClient;
import com.ironsource.mediationsdk.ads.nativead.LevelPlayNativeAd;
import com.ironsource.mediationsdk.ads.nativead.LevelPlayNativeAdListener;
import com.ironsource.mediationsdk.adunit.adapter.utility.AdInfo;
import com.ironsource.mediationsdk.logger.IronSourceError;
import com.unity3d.mediation.LevelPlay;
import com.unity3d.mediation.LevelPlayAdError;
import com.unity3d.mediation.LevelPlayAdInfo;
import com.unity3d.mediation.LevelPlayAdSize;
import com.unity3d.mediation.LevelPlayConfiguration;
import com.unity3d.mediation.LevelPlayInitError;
import com.unity3d.mediation.LevelPlayInitListener;
import com.unity3d.mediation.LevelPlayInitRequest;
import com.unity3d.mediation.banner.LevelPlayBannerAdView;
import com.unity3d.mediation.banner.LevelPlayBannerAdViewListener;
import com.unity3d.mediation.interstitial.LevelPlayInterstitialAd;
import com.unity3d.mediation.interstitial.LevelPlayInterstitialAdListener;
import com.unity3d.mediation.rewarded.LevelPlayReward;
import com.unity3d.mediation.rewarded.LevelPlayRewardedAd;
import com.unity3d.mediation.rewarded.LevelPlayRewardedAdListener;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hybrid Unity LevelPlay Mediation (SDK 9.8.0) + Family-Safe Monetag Direct Link Fallback Manager for JarvisOS.
 * Uses JarvisOS dedicated LevelPlay App Key, Ad Unit IDs, and family-safe Direct Links.
 */
public class LevelPlayAdsManager {

    public static final String APP_KEY = "2ad0f404d";
    public static final String BANNER_AD_UNIT_ID = "nixiisez0aqzyh4l";
    public static final String INTERSTITIAL_AD_UNIT_ID = "ts77xnb7xcqd93ge";
    public static final String REWARDED_AD_UNIT_ID = "1ja3pwu4nj1uplxe";
    public static final String NATIVE_AD_UNIT_ID = "8dbhnhz0hd7ge2ph";

    private static final String REMOTE_ADS_CONFIG_URL = "https://ik7800239-ui.github.io/Jarvis-app/ads-config.js";
    private static final long INTERSTITIAL_COOLDOWN_MS = 120_000L;
    private static final long REWARD_FALLBACK_COOLDOWN_MS = 15_000L;
    private static final long HYBRID_INTERSTITIAL_COOLDOWN_MS = 180_000L;
    private static final String[] DEFAULT_DIRECT_LINKS = {
        "https://uplcm.com/4/12492518",
        "https://uplcm.com/4/12492690"
    };
    private static final String ADS_STATE_PREFS = "jarvisos_ads_state";

    private final Activity activity;
    private final JarvisDbHelper db;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<String> remoteSponsorUrls = new CopyOnWriteArrayList<>();

    private FrameLayout bannerContainer;
    private LevelPlayBannerAdView bannerAdView;
    private LevelPlayInterstitialAd interstitialAd;
    private LevelPlayRewardedAd rewardedAd;
    private LevelPlayNativeAd nativeAd;

    private volatile boolean initialized = false;
    private volatile boolean initializing = false;
    private volatile boolean destroyed = false;
    private volatile boolean bannerLoaded = false;
    private volatile boolean interstitialLoaded = false;
    private volatile boolean rewardedLoaded = false;
    private volatile boolean nativeLoaded = false;
    private volatile String lastStatus = "Initializing LevelPlay + Hybrid Sponsor...";
    private volatile long lastInterstitialShownMs = 0L;
    private volatile String cachedGaid = "";
    private volatile int lastBannerErrCode = 0;
    private volatile int lastInterstitialErrCode = 0;
    private volatile int lastRewardedErrCode = 0;
    private volatile int lastNativeErrCode = 0;
    private volatile boolean sponsorFallbackShowing = false;
    private volatile int directRotateIndex = 0;
    private volatile String nativeTitle = "";
    private volatile String nativeBody = "";
    private volatile String nativeAdvertiser = "";
    private volatile String nativeCta = "";
    private volatile String nativeIconUrl = "";
    private TextView sponsorStripView;

    private int bannerRetryAttempt = 0;
    private int interstitialRetryAttempt = 0;
    private int rewardedRetryAttempt = 0;
    private int nativeRetryAttempt = 0;

    private Runnable pendingRewardEarned;
    private Runnable pendingRewardFailed;
    private Runnable statusListener;

    public LevelPlayAdsManager(Activity activity, JarvisDbHelper db) {
        this.activity = activity;
        this.db = db;
        for (String def : DEFAULT_DIRECT_LINKS) {
            if (isSafePublicUrl(def)) remoteSponsorUrls.add(def);
        }
    }

    public void setStatusListener(Runnable listener) {
        this.statusListener = listener;
    }

    private boolean isActivityAlive() {
        return !destroyed && activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    private long nextRetryDelayMs(int attempt) {
        return Math.min(60_000L, 12_000L * (1L << Math.min(3, Math.max(0, attempt))));
    }

    public boolean isTestSuiteEnabled() {
        return db != null && "1".equals(db.getSetting("levelplay_test_suite", "0"));
    }

    public void setTestSuiteEnabled(boolean enabled) {
        if (db != null) db.setSetting("levelplay_test_suite", enabled ? "1" : "0");
    }

    private boolean isSafePublicUrl(String u) {
        if (u == null) return false;
        String t = u.trim();
        String lower = t.toLowerCase(Locale.US);
        return lower.startsWith("https://") && !lower.contains("popunder") && !lower.contains("onclick");
    }

    public String getSponsorAdUrl() {
        String manual = db != null ? db.getSetting("sponsor_ad_url", "").trim() : "";
        if (isSafePublicUrl(manual)) return manual;
        List<String> pool = new ArrayList<>(remoteSponsorUrls);
        if (!pool.isEmpty()) {
            return pool.get(Math.abs(directRotateIndex % pool.size()));
        }
        String legacy = db != null ? db.getSetting("remote_sponsor_ad_url", "").trim() : "";
        return isSafePublicUrl(legacy) ? legacy : "";
    }

    private synchronized String nextSponsorUrl() {
        String manual = db != null ? db.getSetting("sponsor_ad_url", "").trim() : "";
        if (isSafePublicUrl(manual)) return manual;
        List<String> pool = new ArrayList<>(remoteSponsorUrls);
        if (!pool.isEmpty()) {
            String u = pool.get(Math.abs(directRotateIndex % pool.size()));
            directRotateIndex++;
            return u;
        }
        String legacy = db != null ? db.getSetting("remote_sponsor_ad_url", "").trim() : "";
        return isSafePublicUrl(legacy) ? legacy : "";
    }

    private boolean openExternalSponsorUrl(String url) {
        if (!isActivityAlive() || !isSafePublicUrl(url)) return false;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url.trim()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean openSponsorAd(String sourceTag) {
        String url = nextSponsorUrl();
        if (!openExternalSponsorUrl(url)) {
            lastStatus = "Sponsor URL unavailable.";
            notifyChanged();
            return false;
        }
        lastStatus = "Opened Sponsor Partner Offer (" + (sourceTag == null ? "direct" : sourceTag) + ")";
        notifyChanged();
        return true;
    }

    private SharedPreferences adsStatePrefs() {
        return activity.getSharedPreferences(ADS_STATE_PREFS, Context.MODE_PRIVATE);
    }

    public int getBonusCredits() {
        if (db == null) return 0;
        try {
            return Math.max(0, Integer.parseInt(db.getSetting("ad_bonus_credits", "0")));
        } catch (Exception e) {
            return 0;
        }
    }

    private void syncRemoteAdsConfigAsync() {
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(REMOTE_ADS_CONFIG_URL).openConnection();
                c.setConnectTimeout(4500);
                c.setReadTimeout(4500);
                c.setUseCaches(false);
                if (c.getResponseCode() == 200) {
                    StringBuilder sb = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line).append('\n');
                    }
                    String body = sb.toString();
                    LinkedHashSet<String> foundUrls = new LinkedHashSet<>();
                    Matcher arrM = Pattern.compile("monetagDirectLinkUrls\\s*:\\s*\\[(.*?)\\]", Pattern.DOTALL).matcher(body);
                    if (arrM.find()) {
                        Matcher itemM = Pattern.compile("\"(https://[^\"]+)\"").matcher(arrM.group(1));
                        while (itemM.find()) {
                            String candidate = itemM.group(1).trim();
                            if (isSafePublicUrl(candidate)) foundUrls.add(candidate);
                        }
                    }
                    Matcher m1 = Pattern.compile("(?:monetagDirectLinkUrl|directLinkUrl)\\s*:\\s*\"(https://[^\"]+)\"").matcher(body);
                    while (m1.find()) {
                        String candidate = m1.group(1).trim();
                        if (isSafePublicUrl(candidate)) foundUrls.add(candidate);
                    }
                    if (!foundUrls.isEmpty()) {
                        remoteSponsorUrls.clear();
                        remoteSponsorUrls.addAll(foundUrls);
                        if (db != null) db.setSetting("remote_sponsor_ad_url", remoteSponsorUrls.get(0));
                        mainHandler.post(() -> {
                            updateSponsorFallbackView();
                            notifyChanged();
                        });
                    }
                }
            } catch (Throwable ignored) {}
        }, "jarvisos-ads-sync").start();
    }

    private void fetchGaidAsync() {
        if (!cachedGaid.isEmpty() || activity == null) return;
        new Thread(() -> {
            try {
                AdvertisingIdClient.Info info = AdvertisingIdClient.getAdvertisingIdInfo(activity.getApplicationContext());
                if (info != null && info.getId() != null && !info.getId().trim().isEmpty()) {
                    cachedGaid = info.getId().trim();
                    notifyChanged();
                }
            } catch (Throwable ignored) {}
        }, "jarvisos-gaid").start();
    }

    private String formatAdError(String unitLabel, LevelPlayAdError error) {
        int code = error != null ? error.getErrorCode() : 0;
        String msg = error != null && error.getErrorMessage() != null ? error.getErrorMessage().trim() : "";
        if (msg.length() > 70) msg = msg.substring(0, 70);
        if (code == 509) {
            return unitLabel + ": No Fill (509) — Test Suite ON karein ya LevelPlay me GAID/Store link karein";
        }
        return unitLabel + ": Waiting fill (code " + code + (msg.isEmpty() ? ")" : " • " + msg + ")");
    }

    private void updateSponsorFallbackView() {
        if (bannerContainer == null || !isActivityAlive()) return;
        String sponsorUrl = getSponsorAdUrl();
        if (bannerLoaded || sponsorUrl.isEmpty()) {
            if (sponsorStripView != null) sponsorStripView.setVisibility(View.GONE);
            sponsorFallbackShowing = false;
            setBannerContainerExpanded(bannerLoaded);
            return;
        }
        if (sponsorStripView == null) {
            sponsorStripView = new TextView(activity);
            sponsorStripView.setText("Sponsored • Claim Free Boost & Support JarvisOS  ↗");
            sponsorStripView.setTextColor(Color.parseColor("#E0F2FE"));
            sponsorStripView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            sponsorStripView.setGravity(Gravity.CENTER);
            sponsorStripView.setPadding(20, 14, 20, 14);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.parseColor("#0B1429"));
            bg.setStroke(2, Color.parseColor("#1E3A5F"));
            sponsorStripView.setBackground(bg);
            sponsorStripView.setOnClickListener(v -> openSponsorAd("bottom_banner"));
            bannerContainer.addView(sponsorStripView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        }
        sponsorStripView.setVisibility(View.VISIBLE);
        sponsorFallbackShowing = true;
        setBannerContainerExpanded(true);
    }

    private void setBannerContainerExpanded(boolean expanded) {
        if (bannerContainer == null) return;
        ViewGroup.LayoutParams lp = bannerContainer.getLayoutParams();
        if (lp != null) {
            lp.width = LinearLayout.LayoutParams.MATCH_PARENT;
            lp.height = expanded ? LinearLayout.LayoutParams.WRAP_CONTENT : 1;
            bannerContainer.setLayoutParams(lp);
        }
        bannerContainer.setVisibility(expanded ? View.VISIBLE : View.INVISIBLE);
    }

    public void init(FrameLayout container) {
        this.bannerContainer = container;
        fetchGaidAsync();
        syncRemoteAdsConfigAsync();
        if (destroyed || initialized || initializing) return;
        initializing = true;
        try {
            LevelPlay.setConsent(true);
            LevelPlay.setAdaptersDebug(true);
            if (isTestSuiteEnabled()) {
                LevelPlay.setMetaData("is_test_suite", "enable");
            }
            String userId = "jarvisos_" + Math.abs((activity.getPackageName() + android.os.Build.MODEL).hashCode());
            LevelPlayInitRequest req = new LevelPlayInitRequest.Builder(APP_KEY)
                    .withUserId(userId)
                    .build();

            LevelPlay.init(activity, req, new LevelPlayInitListener() {
                @Override
                public void onInitSuccess(LevelPlayConfiguration configuration) {
                    initialized = true;
                    initializing = false;
                    lastStatus = "Connected (LevelPlay " + safeSdkVersion() + ")";
                    try { LevelPlay.validateIntegration(activity.getApplicationContext()); } catch (Throwable ignored) {}
                    mainHandler.post(() -> {
                        if (!isActivityAlive()) return;
                        setupBanner();
                        setupInterstitial();
                        setupRewarded();
                        setupNativeAd();
                        notifyChanged();
                    });
                }

                @Override
                public void onInitFailed(LevelPlayInitError error) {
                    initialized = false;
                    initializing = false;
                    lastStatus = "Init retry queued: " + (error != null ? error.getErrorMessage() : "network");
                    notifyChanged();
                    mainHandler.postDelayed(() -> {
                        if (isActivityAlive()) init(bannerContainer);
                    }, 18_000L);
                }
            });
        } catch (Throwable t) {
            initializing = false;
            lastStatus = "Ads standby: " + t.getMessage();
            notifyChanged();
        }
    }

    private void setupBanner() {
        if (bannerContainer == null || !isActivityAlive()) return;
        try {
            if (bannerAdView != null) {
                bannerAdView.destroy();
                bannerAdView = null;
            }
            bannerContainer.removeAllViews();
            sponsorStripView = null;

            LevelPlayAdSize adSize = null;
            try { adSize = LevelPlayAdSize.createAdaptiveAdSize(activity); } catch (Throwable ignored) {}
            if (adSize == null || adSize.getWidth() <= 0 || adSize.getHeight() <= 0) {
                adSize = LevelPlayAdSize.BANNER;
            }

            LevelPlayBannerAdView.Config cfg = new LevelPlayBannerAdView.Config.Builder()
                    .setAdSize(adSize)
                    .setPlacementName("jarvisos_main_banner")
                    .build();

            bannerAdView = new LevelPlayBannerAdView(activity, BANNER_AD_UNIT_ID, cfg);
            bannerAdView.setBannerListener(new LevelPlayBannerAdViewListener() {
                @Override
                public void onAdLoaded(LevelPlayAdInfo adInfo) {
                    bannerLoaded = true;
                    lastBannerErrCode = 0;
                    bannerRetryAttempt = 0;
                    lastStatus = "Active • Live Ads Ready";
                    mainHandler.post(() -> {
                        updateSponsorFallbackView();
                        if (bannerContainer != null && isActivityAlive()) {
                            setBannerContainerExpanded(true);
                        }
                        notifyChanged();
                    });
                }

                @Override
                public void onAdLoadFailed(LevelPlayAdError error) {
                    bannerLoaded = false;
                    lastBannerErrCode = error != null ? error.getErrorCode() : 0;
                    lastStatus = formatAdError("Banner", error);
                    long delay = nextRetryDelayMs(bannerRetryAttempt++);
                    mainHandler.post(() -> {
                        updateSponsorFallbackView();
                        notifyChanged();
                    });
                    mainHandler.postDelayed(() -> {
                        if (isActivityAlive() && bannerAdView != null && !bannerLoaded) {
                            try { bannerAdView.loadAd(); } catch (Throwable ignored) {}
                        }
                    }, delay);
                }
            });

            bannerContainer.addView(bannerAdView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
            updateSponsorFallbackView();
            bannerAdView.loadAd();
        } catch (Throwable ignored) {}
    }

    private void setupInterstitial() {
        try {
            interstitialAd = new LevelPlayInterstitialAd(INTERSTITIAL_AD_UNIT_ID);
            interstitialAd.setListener(new LevelPlayInterstitialAdListener() {
                @Override
                public void onAdLoaded(LevelPlayAdInfo adInfo) {
                    interstitialLoaded = true;
                    lastInterstitialErrCode = 0;
                    interstitialRetryAttempt = 0;
                    notifyChanged();
                }

                @Override
                public void onAdLoadFailed(LevelPlayAdError error) {
                    interstitialLoaded = false;
                    lastInterstitialErrCode = error != null ? error.getErrorCode() : 0;
                    if (!bannerLoaded) lastStatus = formatAdError("Interstitial", error);
                    long delay = nextRetryDelayMs(interstitialRetryAttempt++);
                    notifyChanged();
                    mainHandler.postDelayed(() -> {
                        if (isActivityAlive() && interstitialAd != null && !interstitialAd.isAdReady()) {
                            try { interstitialAd.loadAd(); } catch (Throwable ignored) {}
                        }
                    }, delay);
                }

                @Override
                public void onAdDisplayed(LevelPlayAdInfo adInfo) {
                    lastInterstitialShownMs = System.currentTimeMillis();
                }

                @Override
                public void onAdClosed(LevelPlayAdInfo adInfo) {
                    interstitialLoaded = false;
                    try { if (interstitialAd != null) interstitialAd.loadAd(); } catch (Throwable ignored) {}
                    notifyChanged();
                }

                @Override
                public void onAdDisplayFailed(LevelPlayAdError error, LevelPlayAdInfo adInfo) {
                    interstitialLoaded = false;
                    try { if (interstitialAd != null) interstitialAd.loadAd(); } catch (Throwable ignored) {}
                    notifyChanged();
                }
            });
            interstitialAd.loadAd();
        } catch (Throwable ignored) {}
    }

    private void setupRewarded() {
        try {
            rewardedAd = new LevelPlayRewardedAd(REWARDED_AD_UNIT_ID);
            rewardedAd.setListener(new LevelPlayRewardedAdListener() {
                @Override
                public void onAdLoaded(LevelPlayAdInfo adInfo) {
                    rewardedLoaded = true;
                    lastRewardedErrCode = 0;
                    rewardedRetryAttempt = 0;
                    notifyChanged();
                }

                @Override
                public void onAdLoadFailed(LevelPlayAdError error) {
                    rewardedLoaded = false;
                    lastRewardedErrCode = error != null ? error.getErrorCode() : 0;
                    if (!bannerLoaded) lastStatus = formatAdError("Rewarded", error);
                    long delay = nextRetryDelayMs(rewardedRetryAttempt++);
                    notifyChanged();
                    mainHandler.postDelayed(() -> {
                        if (isActivityAlive() && rewardedAd != null && !rewardedAd.isAdReady()) {
                            try { rewardedAd.loadAd(); } catch (Throwable ignored) {}
                        }
                    }, delay);
                }

                @Override
                public void onAdDisplayed(LevelPlayAdInfo adInfo) {}

                @Override
                public void onAdRewarded(LevelPlayReward reward, LevelPlayAdInfo adInfo) {
                    if (db != null) db.setSetting("ad_bonus_credits", String.valueOf(getBonusCredits() + 1));
                    Runnable cb = pendingRewardEarned;
                    pendingRewardEarned = null;
                    pendingRewardFailed = null;
                    if (cb != null) mainHandler.post(cb);
                    notifyChanged();
                }

                @Override
                public void onAdClosed(LevelPlayAdInfo adInfo) {
                    rewardedLoaded = false;
                    try { if (rewardedAd != null) rewardedAd.loadAd(); } catch (Throwable ignored) {}
                    notifyChanged();
                }

                @Override
                public void onAdDisplayFailed(LevelPlayAdError error, LevelPlayAdInfo adInfo) {
                    rewardedLoaded = false;
                    Runnable failCb = pendingRewardFailed;
                    pendingRewardEarned = null;
                    pendingRewardFailed = null;
                    if (failCb != null) mainHandler.post(failCb);
                    try { if (rewardedAd != null) rewardedAd.loadAd(); } catch (Throwable ignored) {}
                    notifyChanged();
                }
            });
            rewardedAd.loadAd();
        } catch (Throwable ignored) {}
    }

    private void setupNativeAd() {
        try {
            if (nativeAd != null) {
                try { nativeAd.destroyAd(); } catch (Throwable ignored) {}
                nativeAd = null;
            }
            nativeAd = new LevelPlayNativeAd.Builder()
                    .withActivity(activity)
                    .withPlacementName("jarvisos_inline_native")
                    .withListener(new LevelPlayNativeAdListener() {
                        @Override
                        public void onAdLoaded(LevelPlayNativeAd ad, AdInfo adInfo) {
                            nativeLoaded = true;
                            lastNativeErrCode = 0;
                            nativeRetryAttempt = 0;
                            nativeTitle = safeStr(ad != null ? ad.getTitle() : "");
                            nativeBody = safeStr(ad != null ? ad.getBody() : "");
                            nativeAdvertiser = safeStr(ad != null ? ad.getAdvertiser() : "");
                            nativeCta = safeStr(ad != null ? ad.getCallToAction() : "");
                            try {
                                nativeIconUrl = (ad != null && ad.getIcon() != null && ad.getIcon().getUri() != null)
                                        ? ad.getIcon().getUri().toString() : "";
                            } catch (Throwable ignored) { nativeIconUrl = ""; }
                            lastStatus = "Active • LevelPlay Native + Hybrid Ready";
                            notifyChanged();
                        }

                        @Override
                        public void onAdLoadFailed(LevelPlayNativeAd ad, IronSourceError error) {
                            nativeLoaded = false;
                            lastNativeErrCode = error != null ? error.getErrorCode() : 0;
                            long delay = nextRetryDelayMs(nativeRetryAttempt++);
                            notifyChanged();
                            mainHandler.postDelayed(() -> {
                                if (isActivityAlive() && nativeAd != null && !nativeLoaded) {
                                    try { nativeAd.loadAd(); } catch (Throwable ignored) {}
                                }
                            }, delay);
                        }

                        @Override
                        public void onAdClicked(LevelPlayNativeAd ad, AdInfo adInfo) {}

                        @Override
                        public void onAdImpression(LevelPlayNativeAd ad, AdInfo adInfo) {}
                    })
                    .build();
            nativeAd.loadAd();
        } catch (Throwable ignored) {}
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    public boolean showRewarded(Runnable onEarned, Runnable onNotReady) {
        if (!initialized) init(bannerContainer);
        try {
            if (rewardedAd != null && rewardedAd.isAdReady() && isActivityAlive()) {
                this.pendingRewardEarned = onEarned;
                this.pendingRewardFailed = onNotReady;
                rewardedAd.showAd(activity, "jarvisos_pro_boost");
                return true;
            }
            if (rewardedAd != null) rewardedAd.loadAd();
        } catch (Throwable ignored) {}

        long now = System.currentTimeMillis();
        long lastFallback = adsStatePrefs().getLong("last_reward_fallback_ms", 0L);
        String sponsorUrl = nextSponsorUrl();
        if (!sponsorUrl.isEmpty() && (now - lastFallback >= REWARD_FALLBACK_COOLDOWN_MS) && openExternalSponsorUrl(sponsorUrl)) {
            adsStatePrefs().edit().putLong("last_reward_fallback_ms", now).apply();
            if (db != null) db.setSetting("ad_bonus_credits", String.valueOf(getBonusCredits() + 1));
            lastStatus = "Hybrid Monetag Sponsor Boost • +1 Credit Unlocked!";
            if (onEarned != null) mainHandler.post(onEarned);
            notifyChanged();
            return true;
        }
        if (onNotReady != null) mainHandler.post(onNotReady);
        return false;
    }

    public boolean showInterstitialExplicit(Runnable onNotReady) {
        boolean shown = showInterstitialWithPlacement("manual_preview", false);
        if (!shown && onNotReady != null) mainHandler.post(onNotReady);
        return shown;
    }

    public boolean showInterstitialWithPlacement(String placement, boolean enforceCooldown) {
        long now = System.currentTimeMillis();
        if (!initialized) init(bannerContainer);
        if (!isActivityAlive()) return false;
        if (enforceCooldown && (now - lastInterstitialShownMs < INTERSTITIAL_COOLDOWN_MS)) return false;
        try {
            if (interstitialAd != null && interstitialAd.isAdReady()) {
                lastInterstitialShownMs = now;
                interstitialAd.showAd(activity, placement);
                return true;
            }
            if (interstitialAd != null) interstitialAd.loadAd();
        } catch (Throwable ignored) {}

        long lastHybrid = adsStatePrefs().getLong("last_hybrid_interstitial_ms", 0L);
        boolean allowExternal = !enforceCooldown
                || ("ide_check_complete".equals(placement) && (now - lastHybrid >= HYBRID_INTERSTITIAL_COOLDOWN_MS));
        if (allowExternal) {
            String sponsorUrl = nextSponsorUrl();
            if (!sponsorUrl.isEmpty() && openExternalSponsorUrl(sponsorUrl)) {
                lastInterstitialShownMs = now;
                adsStatePrefs().edit().putLong("last_hybrid_interstitial_ms", now).apply();
                lastStatus = "Hybrid Sponsor Break shown (" + placement + ")";
                notifyChanged();
                return true;
            }
        }
        return false;
    }

    public void launchTestSuite() {
        try {
            if (!isActivityAlive()) return;
            if (!isTestSuiteEnabled()) {
                setTestSuiteEnabled(true);
                LevelPlay.setMetaData("is_test_suite", "enable");
            }
            if (!initialized) init(bannerContainer);
            LevelPlay.launchTestSuite(activity.getApplicationContext());
            notifyChanged();
        } catch (Throwable t) {
            lastStatus = "Inspector note: " + t.getMessage();
            notifyChanged();
        }
    }

    public void pauseBanner() {
        try { if (bannerAdView != null) bannerAdView.pauseAutoRefresh(); } catch (Throwable ignored) {}
    }

    public void resumeBanner() {
        try {
            if (!initialized && !initializing && bannerContainer != null) {
                init(bannerContainer);
                return;
            }
            if (bannerAdView != null) {
                bannerAdView.resumeAutoRefresh();
                if (!bannerLoaded) bannerAdView.loadAd();
            }
        } catch (Throwable ignored) {}
    }

    public void reloadAllAds() {
        bannerRetryAttempt = 0;
        interstitialRetryAttempt = 0;
        rewardedRetryAttempt = 0;
        lastStatus = "Reloading LevelPlay ad units...";
        updateSponsorFallbackView();
        notifyChanged();
        if (!initialized) {
            if (!initializing && bannerContainer != null) init(bannerContainer);
            return;
        }
        mainHandler.post(() -> {
            if (!isActivityAlive()) return;
            try {
                if (bannerAdView == null) setupBanner();
                else if (!bannerLoaded) bannerAdView.loadAd();
            } catch (Throwable ignored) {}
            try {
                if (interstitialAd == null) setupInterstitial();
                else if (!interstitialAd.isAdReady()) interstitialAd.loadAd();
            } catch (Throwable ignored) {}
            try {
                if (rewardedAd == null) setupRewarded();
                else if (!rewardedAd.isAdReady()) rewardedAd.loadAd();
            } catch (Throwable ignored) {}
            try {
                if (nativeAd == null) setupNativeAd();
                else if (!nativeLoaded) nativeAd.loadAd();
            } catch (Throwable ignored) {}
            notifyChanged();
        });
    }

    public void destroy() {
        destroyed = true;
        mainHandler.removeCallbacksAndMessages(null);
        try { if (bannerAdView != null) bannerAdView.destroy(); } catch (Throwable ignored) {}
        try { if (nativeAd != null) nativeAd.destroyAd(); } catch (Throwable ignored) {}
        bannerAdView = null;
        nativeAd = null;
    }

    public JSONObject getStatusJson() {
        JSONObject j = new JSONObject();
        try {
            j.put("sdkVersion", safeSdkVersion());
            j.put("appKey", APP_KEY);
            j.put("bannerUnit", BANNER_AD_UNIT_ID);
            j.put("interstitialUnit", INTERSTITIAL_AD_UNIT_ID);
            j.put("rewardedUnit", REWARDED_AD_UNIT_ID);
            j.put("nativeUnitId", NATIVE_AD_UNIT_ID);
            j.put("initialized", initialized);
            j.put("bannerLoaded", bannerLoaded);
            j.put("interstitialReady", interstitialAd != null && interstitialAd.isAdReady());
            j.put("rewardedReady", rewardedAd != null && rewardedAd.isAdReady());
            j.put("nativeReady", nativeLoaded);
            j.put("bonusCredits", getBonusCredits());
            j.put("testSuiteEnabled", isTestSuiteEnabled());
            j.put("gaid", cachedGaid);
            j.put("sponsorAdUrl", getSponsorAdUrl());
            j.put("directLinksCount", remoteSponsorUrls.size());
            j.put("sponsorFallbackActive", sponsorFallbackShowing);
            j.put("bannerErrCode", lastBannerErrCode);
            j.put("interstitialErrCode", lastInterstitialErrCode);
            j.put("rewardedErrCode", lastRewardedErrCode);
            j.put("nativeErrCode", lastNativeErrCode);
            j.put("nativeTitle", nativeTitle);
            j.put("nativeBody", nativeBody);
            j.put("nativeAdvertiser", nativeAdvertiser);
            j.put("nativeCta", nativeCta);
            j.put("nativeIconUrl", nativeIconUrl);
            j.put("status", lastStatus);
        } catch (Exception ignored) {}
        return j;
    }

    private String safeSdkVersion() {
        try { return LevelPlay.getSdkVersion(); } catch (Throwable t) { return "9.8.0"; }
    }

    private void notifyChanged() {
        if (statusListener != null && isActivityAlive()) mainHandler.post(statusListener);
    }
}
