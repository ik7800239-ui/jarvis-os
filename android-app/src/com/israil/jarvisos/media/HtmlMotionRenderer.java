package com.israil.jarvisos.media;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Deterministic HTML5 + CSS3 + SVG + WAAPI Motion Graphics Studio Engine.
 * Supports:
 * - 12 modular motion-graphics templates (Phone Arc-Reactor HUD, 10x10 Dot Matrix, Circular Progress Ring,
 *   Hub-and-Spoke Node Network, Ascending Growth Bar Chart, Follow+Comment Cursor CTA, Hazard Warning,
 *   Terminal Code, Bento Stagger, Metric Sparkline, Hero Spotlight, Fanned Finale Group)
 * - Rotating color themes + diagonal/iris/bottom wipe transitions so every video stays distinct
 * - Optional AI-written `script.customHtml` directly scrubbed frame-by-frame via window.__seekTo(tSec, energy, wordIdx)
 */
public final class HtmlMotionRenderer {

    private static final String[][] PALETTES = {
            {"#070B14", "#0D1528", "#22D3EE", "#6366F1"}, // JarvisOS Reel Cosmic Cyan + Indigo
            {"#070B14", "#09212A", "#34D399", "#22D3EE"}, // Emerald Matrix + Cyan
            {"#070B14", "#181036", "#38BDF8", "#A855F7"}, // Neon HUD Cyan + Violet
            {"#0D0712", "#261026", "#FB7185", "#F59E0B"}, // Crimson Core + Amber
            {"#0A0904", "#1E1907", "#FBBF24", "#22D3EE"}, // Thunder Gold + Cyan
            {"#060918", "#121B36", "#38BDF8", "#818CF8"}, // Frost Tech Studio
    };

    private static final String[] DIVERSE_CYCLE = {
            "phone_hud_orb", "dot_matrix_100", "node_network", "terminal_code",
            "bento_stagger", "split_compare", "progress_ring", "growth_bar_chart",
            "metric_counter", "warning_hazard", "social_follow_cta", "kinetic_hook_split",
            "documentary_cut", "hero_spotlight", "finale_group"
    };

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WebView webView;
    private int width;
    private int height;
    private boolean transparentMode = false;
    private android.graphics.Bitmap overlayBmp;
    private Canvas overlayCanvas;
    private volatile boolean ready = false;
    private volatile boolean failed = false;
    private long frameSeq = 1L;

    public boolean prepare(Context ctx, int w, int h, String htmlContent) {
        return prepare(ctx, w, h, htmlContent, false);
    }

    public boolean prepare(Context ctx, int w, int h, String htmlContent, boolean transparentBg) {
        if (ctx == null || htmlContent == null || htmlContent.isEmpty()) return false;
        this.width = Math.max(320, w);
        this.height = Math.max(320, h);
        this.transparentMode = transparentBg;
        this.overlayBmp = android.graphics.Bitmap.createBitmap(this.width, this.height, android.graphics.Bitmap.Config.ARGB_8888);
        this.overlayCanvas = new Canvas(this.overlayBmp);
        final CountDownLatch loadLatch = new CountDownLatch(1);
        final AtomicBoolean pageFinished = new AtomicBoolean(false);

        mainHandler.post(() -> {
            try {
                try {
                    WebView.enableSlowWholeDocumentDraw();
                } catch (Throwable ignored) {}
                WebView wv = new WebView(ctx.getApplicationContext());
                wv.setWillNotDraw(false);
                wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
                wv.setBackgroundColor(transparentBg ? Color.TRANSPARENT : Color.parseColor("#070B14"));
                WebSettings ws = wv.getSettings();
                ws.setJavaScriptEnabled(true);
                ws.setDomStorageEnabled(true);
                ws.setUseWideViewPort(false);
                ws.setLoadWithOverviewMode(false);
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 23) ws.setOffscreenPreRaster(true);
                } catch (Throwable ignored) {}
                wv.setWebViewClient(new WebViewClient() {
                    @Override
                    public void onPageFinished(WebView view, String url) {
                        if (pageFinished.compareAndSet(false, true)) {
                            if (android.os.Build.VERSION.SDK_INT >= 23) {
                                final AtomicBoolean done = new AtomicBoolean(false);
                                try {
                                    view.postVisualStateCallback(1L, new WebView.VisualStateCallback() {
                                        @Override
                                        public void onComplete(long requestId) {
                                            if (done.compareAndSet(false, true)) loadLatch.countDown();
                                        }
                                    });
                                } catch (Throwable ignored) {}
                                view.postDelayed(() -> {
                                    if (done.compareAndSet(false, true)) loadLatch.countDown();
                                }, 180L);
                            } else {
                                view.postDelayed(loadLatch::countDown, 140L);
                            }
                        }
                    }
                });
                wv.measure(
                        View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                wv.layout(0, 0, width, height);
                wv.loadDataWithBaseURL("https://jarvis.local/", htmlContent, "text/html", "UTF-8", null);
                this.webView = wv;
            } catch (Throwable t) {
                failed = true;
                loadLatch.countDown();
            }
        });

        try {
            boolean loaded = loadLatch.await(5000L, TimeUnit.MILLISECONDS);
            if (!loaded || failed || webView == null) {
                release();
                return false;
            }
            Thread.sleep(60L);
            ready = true;
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            release();
            return false;
        }
    }

    private static boolean hasVisiblePaintedPixels(android.graphics.Bitmap bmp, boolean transparentOverlay) {
        if (bmp == null || bmp.isRecycled()) return false;
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int hits = 0;
        int bgCol = bmp.getPixel(4, 4);
        double[] bands = {0.14, 0.36, 0.56, 0.84};
        for (double bf : bands) {
            int py = Math.min(h - 1, Math.max(0, (int) (h * bf)));
            for (int xi = 1; xi <= 7; xi++) {
                int px = Math.min(w - 1, (w * xi) / 8);
                int p = bmp.getPixel(px, py);
                if (transparentOverlay ? (Color.alpha(p) > 16) : (p != bgCol)) {
                    hits++;
                    if (hits >= 3) return true;
                }
            }
        }
        return hits >= 2;
    }

    public boolean renderFrame(Canvas dstCanvas, float tSec, float energy, int activeWordIdx) {
        if (!ready || failed || webView == null || dstCanvas == null || overlayBmp == null || overlayCanvas == null) {
            return false;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean drawn = new AtomicBoolean(false);
        final AtomicBoolean captured = new AtomicBoolean(false);
        final long seq = ++frameSeq;
        final String js = String.format(
                Locale.US,
                "window.__seekTo && window.__seekTo(%.4f, %.3f, %d); void(document.body && document.body.offsetHeight);",
                tSec, energy, activeWordIdx);

        mainHandler.post(() -> {
            WebView wv = this.webView;
            if (wv == null || overlayBmp == null || overlayCanvas == null) {
                latch.countDown();
                return;
            }
            Runnable captureRun = () -> {
                if (!captured.compareAndSet(false, true)) return;
                try {
                    overlayBmp.eraseColor(transparentMode ? Color.TRANSPARENT : Color.parseColor("#070B14"));
                    wv.invalidate();
                    wv.draw(overlayCanvas);
                    if (hasVisiblePaintedPixels(overlayBmp, transparentMode)) {
                        dstCanvas.drawBitmap(overlayBmp, 0f, 0f, null);
                        drawn.set(true);
                    }
                } catch (Throwable ignored) {
                } finally {
                    latch.countDown();
                }
            };
            try {
                wv.evaluateJavascript(js, val -> {
                    if (android.os.Build.VERSION.SDK_INT >= 23) {
                        try {
                            wv.postVisualStateCallback(seq, new WebView.VisualStateCallback() {
                                @Override
                                public void onComplete(long requestId) {
                                    wv.post(captureRun);
                                }
                            });
                        } catch (Throwable ignored) {}
                    }
                    wv.postDelayed(captureRun, 36L);
                });
            } catch (Throwable t) {
                latch.countDown();
            }
        });

        try {
            latch.await(420L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        return drawn.get();
    }

    public void release() {
        ready = false;
        if (overlayBmp != null) {
            try { overlayBmp.recycle(); } catch (Throwable ignored) {}
            overlayBmp = null;
            overlayCanvas = null;
        }
        mainHandler.post(() -> {
            if (webView != null) {
                try {
                    webView.stopLoading();
                    webView.destroy();
                } catch (Throwable ignored) {}
                webView = null;
            }
        });
    }

    public static void exportHtmlFile(File outFile, String htmlContent) {
        if (outFile == null || htmlContent == null) return;
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            fos.write(htmlContent.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    public static String buildMotionHtml(
            StoryScript script, int w, int h, float totalDurSec,
            float[] sceneStarts, float[] sceneDurs, List<EdgeTtsV2.WordTiming> words) {
        return buildMotionHtml(script, w, h, totalDurSec, sceneStarts, sceneDurs, words, false, null);
    }

    public static String buildMotionHtml(
            StoryScript script, int w, int h, float totalDurSec,
            float[] sceneStarts, float[] sceneDurs, List<EdgeTtsV2.WordTiming> words,
            boolean hudMode, String[] sceneStickers) {
        try {
            if (script.customHtml != null && script.customHtml.trim().length() > 160
                    && script.customHtml.contains("__seekTo")) {
                return script.customHtml;
            }
            VideoStyleCloner.StyleBlueprint bp = script.blueprint;
            int seed = Math.abs((script.title == null ? "jarvis" : script.title).hashCode()
                    + (int) (System.currentTimeMillis() / 3000L));
            String[] pal = PALETTES[seed % PALETTES.length];
            String cTop = (bp != null && bp.colorBgTop != 0) ? toHex(bp.colorBgTop) : pal[0];
            String cBot = (bp != null && bp.colorBgBottom != 0) ? toHex(bp.colorBgBottom) : pal[1];
            String cAcc = (bp != null && bp.colorAccent != 0) ? toHex(bp.colorAccent) : pal[2];
            String cSec = pal[3];

            JSONArray scenesJson = new JSONArray();
            int n = script.scenes.size();
            Set<String> usedRecipes = new HashSet<>();
            String prevRecipe = "";
            for (int i = 0; i < n; i++) {
                StoryScript.Scene sc = script.scenes.get(i);
                float st = (sceneStarts != null && i < sceneStarts.length) ? sceneStarts[i] : (i * (totalDurSec / Math.max(1, n)));
                float dur = (sceneDurs != null && i < sceneDurs.length) ? sceneDurs[i] : (totalDurSec / Math.max(1, n));
                String recipe = resolveRecipe(script, sc, i, n, seed, prevRecipe, usedRecipes);
                prevRecipe = recipe;
                usedRecipes.add(recipe);
                String numStr = extractNumericStat(sc.subtitle + " " + sc.narration);
                String trKind = (i == 0) ? "none" : ((i + seed) % 3 == 0 ? "diagonal_wipe" : ((i + seed) % 3 == 1 ? "circle_iris" : "bottom_wipe"));
                boolean hasExplicitRecipe = sc.recipe != null && !sc.recipe.trim().isEmpty();
                scenesJson.put(new JSONObject()
                        .put("idx", i)
                        .put("badge", sc.badge == null || sc.badge.trim().isEmpty() ? ("STEP " + (i + 1)) : sc.badge.trim())
                        .put("subtitle", sc.subtitle == null ? "" : sc.subtitle.trim())
                        .put("narration", sc.narration == null ? "" : sc.narration.trim())
                        .put("recipe", recipe)
                        .put("sticker", (sceneStickers != null && i < sceneStickers.length && sceneStickers[i] != null) ? sceneStickers[i] : "")
                        .put("stat", numStr)
                        .put("transition", trKind)
                        .put("start", st)
                        .put("dur", Math.max(0.6f, dur)));
            }

            JSONArray wordsJson = new JSONArray();
            if (words != null) {
                for (EdgeTtsV2.WordTiming wt : words) {
                    wordsJson.put(new JSONObject()
                            .put("w", wt.word)
                            .put("s", wt.startSec)
                            .put("e", wt.endSec));
                }
            }

            boolean portrait = h > w;
            String dataJson = new JSONObject()
                    .put("title", script.title == null ? "JARVIS Studio" : script.title)
                    .put("total", Math.max(1.0f, totalDurSec))
                    .put("w", w)
                    .put("h", h)
                    .put("portrait", portrait)
                    .put("cTop", cTop)
                    .put("cBot", cBot)
                    .put("cAcc", cAcc)
                    .put("cSec", cSec)
                    .put("seed", seed)
                    .put("hudMode", hudMode)
                    .put("scenes", scenesJson)
                    .put("words", wordsJson)
                    .toString();

            return "<!doctype html><html><head><meta charset='utf-8'>"
                    + "<meta name='viewport' content='width=" + w + ",initial-scale=1,maximum-scale=1,user-scalable=no'>"
                    + "<style>"
                    + "*{box-sizing:border-box;margin:0;padding:0}"
                    + "html,body{width:" + w + "px;height:" + h + "px;overflow:hidden;background:" + (hudMode ? "transparent" : cTop) + ";color:#f8fafc;"
                    + "font-family:system-ui,-apple-system,'Segoe UI',Roboto,sans-serif;-webkit-font-smoothing:antialiased}"
                    + ".stage{position:relative;width:100%;height:100%;overflow:hidden;"
                    + (hudMode
                        ? "background:linear-gradient(180deg,rgba(4,8,20,.60) 0%,rgba(4,8,20,.16) 44%,rgba(4,8,20,.82) 100%)}"
                        : ("background:radial-gradient(circle at 22% 18%, " + cAcc + "36 0%, transparent 48%),radial-gradient(circle at 80% 78%, " + cSec + "34 0%, transparent 52%),linear-gradient(165deg," + cTop + " 0%," + cBot + " 100%)}"))
                    + ".grid{position:absolute;inset:-48px;opacity:" + (hudMode ? ".08" : ".18") + ";"
                    + "background-image:linear-gradient(rgba(255,255,255,.16) 1px,transparent 1px),"
                    + "linear-gradient(90deg,rgba(255,255,255,.16) 1px,transparent 1px);background-size:44px 44px}"
                    + ".aura{position:absolute;left:50%;top:44%;width:" + (int) (w * 0.9) + "px;height:" + (int) (w * 0.9) + "px;"
                    + "margin-left:" + (int) (-w * 0.45) + "px;margin-top:" + (int) (-w * 0.45) + "px;border-radius:50%;"
                    + "background:radial-gradient(circle," + cAcc + "38 0%,transparent 68%);pointer-events:none}"
                    + ".particles{position:absolute;inset:0;pointer-events:none;z-index:2}"
                    + ".progWrap{position:absolute;top:0;left:0;right:0;height:4px;background:rgba(255,255,255,.10);z-index:30}"
                    + ".progBar{height:100%;width:0%;background:linear-gradient(90deg," + cAcc + "," + cSec + ")}"
                    + ".hudTop{position:absolute;top:" + (portrait ? 34 : 20) + "px;left:28px;right:28px;display:flex;justify-content:space-between;align-items:center;z-index:25}"
                    + ".brandPill{display:inline-flex;align-items:center;gap:8px;padding:8px 16px;border-radius:999px;background:rgba(8,14,28,.84);border:1.2px solid " + cAcc + "66;font-size:" + (portrait ? 16 : 15) + "px;font-weight:800;letter-spacing:.8px;color:#e2e8f0}"
                    + ".brandDot{width:8px;height:8px;border-radius:50%;background:" + cAcc + ";box-shadow:0 0 10px " + cAcc + ";display:inline-block}"
                    + ".stepPill{padding:8px 16px;border-radius:999px;background:rgba(15,23,42,.84);border:1px solid rgba(148,163,184,.28);font-size:" + (portrait ? 15 : 14) + "px;font-weight:800;color:" + cAcc + "}"
                    + ".hero{position:absolute;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center;padding:" + (portrait ? "104px 36px 210px" : "68px 72px 135px") + ";z-index:10}"
                    + ".topHook{font-size:" + (portrait ? 46 : 40) + "px;font-weight:900;text-align:center;line-height:1.12;letter-spacing:-.8px;margin-bottom:14px;text-shadow:0 8px 28px rgba(0,0,0,.65)}"
                    + ".pillTag{display:inline-block;padding:7px 18px;border-radius:999px;background:" + cAcc + "20;border:1.2px solid " + cAcc + "88;color:" + cAcc + ";font-size:15px;font-weight:900;letter-spacing:1.3px;text-transform:uppercase;margin-bottom:14px}"
                    + ".cardShell{position:relative;width:100%;max-width:" + (portrait ? 640 : 880) + "px;border-radius:28px;overflow:hidden;"
                    + "background:linear-gradient(155deg,rgba(11,18,36,.94),rgba(7,11,20,.97));border:1.5px solid " + cAcc + "77;"
                    + "box-shadow:0 24px 64px rgba(0,0,0,.65),0 0 38px " + cAcc + "20;padding:" + (portrait ? "28px 26px" : "24px 32px") + "}"
                    + ".sheen{position:absolute;top:-30%;left:-60%;width:44%;height:160%;background:linear-gradient(90deg,transparent,rgba(255,255,255,.12),transparent);transform:skewX(-22deg);pointer-events:none}"
                    + ".statVal{font-size:" + (portrait ? 78 : 70) + "px;font-weight:900;font-variant-numeric:tabular-nums;letter-spacing:-1.8px;color:" + cAcc + ";line-height:1.0}"
                    + ".h1{font-size:" + (portrait ? 38 : 34) + "px;line-height:1.15;font-weight:900;letter-spacing:-0.6px;color:#ffffff}"
                    + ".sub{margin-top:10px;font-size:" + (portrait ? 21 : 19) + "px;line-height:1.38;color:#cbd5e1;font-weight:500}"
                    + ".bento{display:flex;flex-direction:column;gap:11px;margin-top:14px}"
                    + ".tile{display:flex;align-items:center;gap:14px;padding:14px 18px;border-radius:16px;background:rgba(15,23,42,.85);border:1px solid rgba(34,211,238,.24)}"
                    + ".tileChk{width:26px;height:26px;border-radius:50%;background:rgba(16,185,129,.22);border:1.5px solid #10b981;color:#34d399;font-size:15px;font-weight:900;display:flex;align-items:center;justify-content:center;flex-shrink:0}"
                    + ".term{margin-top:10px;padding:20px 22px;border-radius:18px;background:#020617;border:1.2px solid #1e293b;font-family:ui-monospace,SFMono-Regular,Consolas,monospace;font-size:" + (portrait ? 19 : 17) + "px;line-height:1.55;color:#e2e8f0;text-align:left}"
                    + ".dots{display:flex;gap:8px;margin-bottom:12px}.dots span{width:10px;height:10px;border-radius:50%;display:inline-block}"
                    + ".fan{display:flex;gap:12px;margin-top:16px;justify-content:center}.fanCard{flex:1;padding:14px 10px;border-radius:18px;background:rgba(255,255,255,.07);border:1px solid " + cAcc + "66;text-align:center}"
                    + ".hazardBand{position:absolute;left:-40px;right:-40px;height:26px;background:repeating-linear-gradient(-45deg,#fbbf24,#fbbf24 18px,#111827 18px,#111827 36px)}"
                    + ".wipeLayer{position:absolute;inset:0;pointer-events:none;z-index:22;display:none}"
                    + ".capWrap{position:absolute;left:24px;right:24px;bottom:" + (portrait ? 56 : 24) + "px;display:flex;flex-direction:column;align-items:center;gap:10px;z-index:26}"
                    + ".capPill{display:flex;flex-wrap:wrap;justify-content:center;align-items:center;gap:8px 14px;padding:4px 8px;text-align:center;font-size:" + (portrait ? 46 : 38) + "px;font-weight:900;line-height:1.24;max-width:96%}"
                    + ".wOn{display:inline-block;color:#FFFFFF;background:rgba(6,17,36,.92);border:2.5px solid " + cAcc + ";border-radius:14px;padding:4px 15px;transform:scale(1.05);text-shadow:0 4px 16px rgba(0,0,0,.95);box-shadow:0 0 22px " + cAcc + "55}"
                    + ".wOff{display:inline-block;color:#f1f5f9;-webkit-text-stroke:2.5px #020617;paint-order:stroke fill;text-shadow:0 5px 16px rgba(0,0,0,.92);padding:4px 2px}"
                    + ".bgWord{position:absolute;left:50%;top:44%;transform:translate(-50%,-50%);font-size:" + (portrait ? 168 : 140) + "px;font-weight:950;letter-spacing:5px;color:rgba(255,255,255,.045);white-space:nowrap;pointer-events:none;z-index:1;text-transform:uppercase}"
                    + ".wm{font-size:13px;font-weight:800;letter-spacing:2.2px;color:rgba(255,255,255,.46);text-shadow:0 2px 6px rgba(0,0,0,.8)}"
                    + "</style></head><body>"
                    + "<div class='stage'>"
                    + "  <div class='grid' id='bgGrid'></div>"
                    + "  <div class='bgWord' id='bgWord'></div>"
                    + "  <div class='aura' id='bgAura'></div>"
                    + "  <svg class='particles' id='ptSvg' viewBox='0 0 " + w + " " + h + "'></svg>"
                    + "  <div class='progWrap'><div class='progBar' id='progBar'></div></div>"
                    + "  <div class='hudTop'><div class='brandPill' id='brandPill'></div><div class='stepPill' id='stepPill'></div></div>"
                    + "  <div class='hero' id='heroSlot'></div>"
                    + "  <div class='wipeLayer' id='wipeLayer'></div>"
                    + "  <div class='capWrap'><div class='capPill' id='capPill'></div><div class='wm'>@JARVIS.STUDIO</div></div>"
                    + "</div>"
                    + "<script>"
                    + "const DATA=" + dataJson + ";"
                    + "const easeOut=t=>1-Math.pow(1-Math.max(0,Math.min(1,t)),3);"
                    + "function esc(s){return String(s||'').replace(/[&<>]/g,c=>c==='&'?'&amp;':c==='<'?'&lt;':'&gt;');}"
                    + "function drawParticles(t){"
                    + "  let s='';const pts=20;for(let i=0;i<pts;i++){"
                    + "    const px=((Math.sin(i*1.9+t*.28)*.44+.5)*DATA.w).toFixed(1);"
                    + "    const py=(((i*79+t*40)%DATA.h)).toFixed(1);"
                    + "    const r=(2.0+(i%4)*1.3).toFixed(1);"
                    + "    const col=(i%2===0)?DATA.cAcc:DATA.cSec;"
                    + "    s+=`<circle cx='${px}' cy='${py}' r='${r}' fill='${col}' opacity='0.34'/>`;"
                    + "  }return s;"
                    + "}"
                    + "function renderPhoneHud(sc,p,eOut,t){"
                    + "  const rot1=(t*48)%360,rot2=-(t*34)%360;"
                    + "  return `<div style='opacity:${eOut};transform:scale(${0.92+0.08*eOut});display:flex;flex-direction:column;align-items:center;text-align:center'>"
                    + "    <svg viewBox='0 0 280 230' style='width:min(76vw,340px);height:auto;display:block;margin-bottom:8px'>"
                    + "      <circle cx='140' cy='115' r='96' fill='none' stroke='${DATA.cAcc}' stroke-width='2.2' stroke-dasharray='14 10' transform='rotate(${rot1} 140 115)' opacity='.65'/>"
                    + "      <circle cx='140' cy='115' r='70' fill='none' stroke='${DATA.cSec}' stroke-width='2.6' stroke-dasharray='9 8' transform='rotate(${rot2} 140 115)' opacity='.78'/>"
                    + "      <circle cx='140' cy='115' r='44' fill='${DATA.cAcc}18' stroke='${DATA.cAcc}' stroke-width='2'/>"
                    + "      <rect x='118' y='93' width='44' height='44' rx='12' fill='rgba(7,11,20,.92)' stroke='${DATA.cAcc}' stroke-width='3'/>"
                    + "      <circle cx='140' cy='115' r='11' fill='${DATA.cAcc}'/>"
                    + "    </svg>"
                    + "    <div class='pillTag' style='margin-bottom:10px'>${esc(sc.badge||'SYSTEM CORE')}</div>"
                    + "    <div style='font-size:" + (portrait ? 54 : 44) + "px;font-weight:950;line-height:1.06;color:#fff;letter-spacing:-1px;text-shadow:0 10px 30px rgba(0,0,0,.75)'>${esc(sc.subtitle||DATA.title)}</div>"
                    + "    <div style='margin-top:14px;font-size:21px;font-weight:700;color:${DATA.cAcc}'>${esc((sc.narration||'').slice(0,68))}</div>"
                    + "  </div>`;"
                    + "}"
                    + "function renderDotMatrix(sc,p,eOut){"
                    + "  const raw=sc.stat||'100+';const m=raw.match(/([0-9]+(?:\\.[0-9]+)?)/);const num=m?parseFloat(m[1]):100;"
                    + "  const pfx=raw.slice(0,m?m.index:0);const sfx=m?raw.slice(m.index+m[1].length):'';"
                    + "  const prog=Math.min(1,easeOut(p*1.55));const curV=Math.round(num*prog);const lit=Math.max(12,Math.round(60*prog));"
                    + "  let dots='';for(let r=0;r<5;r++){for(let c=0;c<12;c++){const idx=r*12+c;const on=idx<lit;const col=idx<24?DATA.cAcc:(on?'#34d399':'rgba(255,255,255,.14)');"
                    + "    dots+=`<circle cx='${18+c*24}' cy='${18+r*26}' r='8' fill='${col}' opacity='${on?0.96:0.4}'/>`;}}"
                    + "  const pct=Math.max(24,Math.round(prog*88));"
                    + "  return `<div class='pillTag'>${esc(sc.badge)}</div>"
                    + "  <div class='statVal' style='text-align:center'>${esc(pfx)}${curV}${esc(sfx)}</div>"
                    + "  <div class='cardShell' style='margin-top:16px;opacity:${eOut};transform:translate3d(0,${(1-eOut)*22}px,0)'>"
                    + "    <svg viewBox='0 0 300 144' style='width:100%;height:auto;display:block'>${dots}</svg>"
                    + "    <div style='margin-top:12px;height:12px;border-radius:999px;background:rgba(255,255,255,.10);overflow:hidden'><div style='width:${pct}%;height:100%;background:linear-gradient(90deg,#10b981,${DATA.cAcc});border-radius:999px'></div></div>"
                    + "    <div class='h1' style='margin-top:12px;text-align:center;font-size:28px'>${esc(sc.subtitle||DATA.title)}</div>"
                    + "  </div>`;"
                    + "}"
                    + "function renderProgressRing(sc,p,eOut){"
                    + "  const raw=sc.stat||'99%';const m=raw.match(/([0-9]+(?:\\.[0-9]+)?)/);const num=m?parseFloat(m[1]):99;"
                    + "  const sfx=m?raw.slice(m.index+m[1].length):'';const prog=Math.min(1,easeOut(p*1.5));const curV=Math.round(num*prog);"
                    + "  const C=2*Math.PI*102;const off=(C*(1-prog*0.86)).toFixed(1);"
                    + "  let nodes='';const nc=12;for(let k=0;k<nc;k++){if((k/nc)<=prog){const ang=-Math.PI/2+(k/nc)*(2*Math.PI*0.86);const x=150+102*Math.cos(ang),y=130+102*Math.sin(ang);nodes+=`<circle cx='${x.toFixed(1)}' cy='${y.toFixed(1)}' r='11' fill='${k%2?DATA.cSec:DATA.cAcc}' stroke='#fff' stroke-width='2'/>`;}}"
                    + "  return `<div class='topHook' style='opacity:${eOut}'>${esc(sc.badge)}</div>"
                    + "  <svg viewBox='0 0 300 260' style='width:min(82vw,370px);height:auto;overflow:visible'>"
                    + "    <circle cx='150' cy='130' r='102' fill='none' stroke='rgba(255,255,255,.12)' stroke-width='16'/>"
                    + "    <circle cx='150' cy='130' r='102' fill='none' stroke='${DATA.cAcc}' stroke-width='16' stroke-linecap='round' stroke-dasharray='${C.toFixed(1)}' stroke-dashoffset='${off}' transform='rotate(-90 150 130)'/>"
                    + "    ${nodes}"
                    + "    <text x='150' y='136' text-anchor='middle' fill='#fff' font-size='44' font-weight='900'>${curV}${esc(sfx)}</text>"
                    + "    <text x='150' y='164' text-anchor='middle' fill='${DATA.cAcc}' font-size='14' font-weight='800'>${esc(sc.subtitle.slice(0,22))}</text>"
                    + "  </svg>`;"
                    + "}"
                    + "function renderNodeNetwork(sc,p,eOut){"
                    + "  const prog=Math.min(1,easeOut(p*1.55));let spokes='',sats='',pulses='';const count=6;"
                    + "  const cols=[DATA.cAcc,DATA.cSec,'#34d399','#fbbf24','#f472b6','#38bdf8'];"
                    + "  const kws=((sc.narration||'')+' '+(sc.subtitle||'')).replace(/[^a-zA-Z0-9 ]/g,' ').split(/\\s+/).filter(w=>w.length>=3).slice(0,6);"
                    + "  const defs=['MODELS','API','CLOUD','FAST','SYNC','CORE'];"
                    + "  const ph=(p*2.4)%1.0;"
                    + "  for(let k=0;k<count;k++){const ang=(k/count)*Math.PI*2-Math.PI/2;const dist=98*prog;const sx=150+dist*Math.cos(ang),sy=130+dist*Math.sin(ang);"
                    + "    const px=150+dist*ph*Math.cos(ang),py=130+dist*ph*Math.sin(ang);"
                    + "    const lb=(kws[k]||defs[k]).slice(0,8).toUpperCase();"
                    + "    spokes+=`<line x1='150' y1='130' x2='${sx.toFixed(1)}' y2='${sy.toFixed(1)}' stroke='${cols[k]}' stroke-width='2.2' opacity='.55'/>`;"
                    + "    pulses+=`<circle cx='${px.toFixed(1)}' cy='${py.toFixed(1)}' r='4.2' fill='#fff' opacity='${prog>0.35?(1-ph*0.55).toFixed(2):0}'/>`;"
                    + "    sats+=`<g opacity='${prog}'><rect x='${(sx-34).toFixed(1)}' y='${(sy-14).toFixed(1)}' width='68' height='28' rx='14' fill='#0B1224' stroke='${cols[k]}' stroke-width='2'/><text x='${sx.toFixed(1)}' y='${(sy+4).toFixed(1)}' text-anchor='middle' fill='#f8fafc' font-size='10.5' font-weight='800'>${esc(lb)}</text></g>`;}"
                    + "  return `<div class='pillTag'>${esc(sc.badge)}</div>"
                    + "  <svg viewBox='0 0 300 260' style='width:min(88vw,420px);height:auto;overflow:visible'>"
                    + "    <circle cx='150' cy='130' r='98' fill='none' stroke='${DATA.cAcc}44' stroke-width='2' stroke-dasharray='6 6'/>"
                    + "    ${spokes}${pulses}"
                    + "    <circle cx='150' cy='130' r='34' fill='#0B1224' stroke='${DATA.cAcc}' stroke-width='3'/><text x='150' y='135' text-anchor='middle' fill='${DATA.cAcc}' font-size='12' font-weight='900'>JARVIS</text>"
                    + "    ${sats}"
                    + "  </svg><div class='topHook' style='margin-top:10px;font-size:32px'>${esc(sc.subtitle||DATA.title)}</div>`;"
                    + "}"
                    + "function renderSplitCompare(sc,p,eOut){"
                    + "  const pts=(sc.narration||sc.subtitle||'').split(/[,;.।]+/).map(x=>x.trim()).filter(Boolean);"
                    + "  const s1=(pts[0]||sc.subtitle||'SOURCE NODE').slice(0,44);const s2=(pts[1]||DATA.title||'ACTIVE FAILOVER').slice(0,44);"
                    + "  return `<div class='pillTag'>${esc(sc.badge)}</div><div class='cardShell' style='opacity:${eOut};transform:translate3d(0,${(1-eOut)*22}px,0)'>"
                    + "    <div style='padding:14px 16px;border-radius:16px;background:rgba(245,158,11,.12);border:1.5px solid #f59e0b;display:flex;justify-content:space-between;align-items:center'><span style='font-size:18px;font-weight:800'>${esc(s1)}</span><span style='padding:4px 10px;border-radius:999px;background:#ef4444;color:#fff;font-size:12px;font-weight:900'>STEP 01</span></div>"
                    + "    <div style='text-align:center;font-size:28px;font-weight:900;color:${DATA.cAcc};margin:8px 0'>↓</div>"
                    + "    <div style='padding:14px 16px;border-radius:16px;background:rgba(16,185,129,.14);border:1.5px solid #10b981;display:flex;justify-content:space-between;align-items:center'><span style='font-size:18px;font-weight:800'>${esc(s2)}</span><span style='padding:4px 10px;border-radius:999px;background:#10b981;color:#040814;font-size:12px;font-weight:900'>READY</span></div>"
                    + "  </div>`;"
                    + "}"
                    + "function renderDocumentaryCut(sc,p,eOut){"
                    + "  const bw=Math.min(100,Math.round(easeOut(p*1.6)*100));"
                    + "  return `<div style='width:100%;height:100%;display:flex;flex-direction:column;justify-content:space-between;padding:12px 0 38px'>"
                    + "    <div style='display:flex;justify-content:space-between;align-items:center;opacity:${eOut}'>"
                    + "      <span style='padding:6px 14px;border-radius:999px;background:rgba(239,68,68,.24);border:1px solid #ef4444;color:#fca5a5;font-size:13px;font-weight:900;letter-spacing:1.4px'>● ARCHIVE // ${esc(sc.badge)}</span>"
                    + "    </div>"
                    + "    <div style='margin-top:auto;padding:16px 20px;border-radius:20px;background:linear-gradient(135deg,rgba(6,10,24,.88),rgba(12,18,38,.78));border-left:5px solid ${DATA.cAcc};box-shadow:0 16px 40px rgba(0,0,0,.6);opacity:${eOut};transform:translate3d(${(1-eOut)*-26}px,0,0)'>"
                    + "      <div style='width:${bw}%;height:3px;background:${DATA.cAcc};border-radius:2px;margin-bottom:8px'></div>"
                    + "      <div style='font-size:28px;font-weight:900;color:#fff;line-height:1.18'>${esc(sc.subtitle||DATA.title)}</div>"
                    + "      <div style='margin-top:6px;font-size:17px;color:#cbd5e1;font-weight:600'>${esc(sc.narration.slice(0,90))}</div>"
                    + "    </div>"
                    + "  </div>`;"
                    + "}"
                    + "function renderKineticHookSplit(sc,p,eOut){"
                    + "  const words=(sc.subtitle||DATA.title).trim().split(/\\s+/);const half=Math.max(1,Math.ceil(words.length/2));"
                    + "  const l1=words.slice(0,half).join(' '),l2=words.slice(half).join(' ')||sc.badge;"
                    + "  return `<div class='pillTag' style='opacity:${eOut}'>${esc(sc.badge)}</div>"
                    + "  <div style='text-align:center;opacity:${eOut};transform:translate3d(${(1-eOut)*-36}px,0,0);font-size:52px;font-weight:950;line-height:1.05;color:#fff;text-transform:uppercase;text-shadow:0 10px 30px rgba(0,0,0,.7)'>${esc(l1)}</div>"
                    + "  <div style='text-align:center;margin-top:6px;opacity:${eOut};transform:translate3d(${(1-eOut)*36}px,0,0) scale(${0.92+0.08*eOut});font-size:56px;font-weight:950;line-height:1.05;color:${DATA.cAcc};text-transform:uppercase;text-shadow:0 0 32px ${DATA.cAcc}88'>${esc(l2)}</div>"
                    + "  <div style='width:${Math.round(eOut*220)}px;height:6px;border-radius:999px;background:linear-gradient(90deg,${DATA.cAcc},${DATA.cSec});margin:16px auto'></div>"
                    + "  <div class='sub' style='text-align:center;max-width:88%;font-size:22px;color:#e2e8f0;font-weight:700'>${esc(sc.narration.slice(0,90))}</div>`;"
                    + "}"
                    + "function renderGrowthBars(sc,p,eOut){"
                    + "  const prog=Math.min(1,easeOut(p*1.5));const vals=[42,68,94,126,162,198];let bars='',pts=[];"
                    + "  vals.forEach((h,k)=>{const bh=Math.round(h*Math.min(1,Math.max(0,prog*1.3-k*0.09)));const x=26+k*44,y=220-bh;pts.push(`${x+16},${y-12}`);"
                    + "    bars+=`<rect x='${x}' y='${y}' width='32' height='${bh}' rx='8' fill='${k%2?DATA.cSec:DATA.cAcc}' opacity='0.92'/>`;});"
                    + "  return `<div class='pillTag'>${esc(sc.badge)}</div><div class='cardShell' style='opacity:${eOut}'>"
                    + "    <svg viewBox='0 0 300 232' style='width:100%;height:auto;display:block'>${bars}"
                    + "      <polyline points='${pts.join(' ')}' fill='none' stroke='#22c55e' stroke-width='5' stroke-linecap='round' stroke-linejoin='round'/>"
                    + "    </svg><div class='h1' style='text-align:center;margin-top:10px;font-size:30px'>${esc(sc.subtitle)}</div></div>`;"
                    + "}"
                    + "function renderSocialFollowCta(sc,p,eOut){"
                    + "  const clicked=p>0.38;const curX=160-Math.min(1,p/0.35)*30,curY=120-Math.min(1,p/0.35)*50;"
                    + "  const typed=sc.subtitle.split(/\\s+/)[0]||'JOIN';const showC=typed.slice(0,Math.max(1,Math.round(typed.length*Math.max(0,(p-0.42)/0.45))));"
                    + "  return `<div class='pillTag'>${esc(sc.badge)}</div><div class='cardShell' style='text-align:center;opacity:${eOut}'>"
                    + "    <div style='display:inline-flex;align-items:center;gap:10px;padding:14px 30px;border-radius:999px;font-size:26px;font-weight:900;background:${clicked?'#22c55e':'#2563eb'};color:#fff;box-shadow:0 12px 30px rgba(0,0,0,.4)'>"
                    + "      ${clicked?'✓ Following':'+ Follow'}</div>"
                    + "    <div style='position:relative;height:14px'><div style='position:absolute;left:${curX}px;top:${curY-80}px;font-size:34px'>👆</div></div>"
                    + "    <div style='margin-top:26px;padding:14px 18px;border-radius:999px;background:#fff;color:#0f172a;font-size:22px;font-weight:800;display:flex;justify-content:space-between;align-items:center'>"
                    + "      <span>💬 ${esc(showC)}<span style='opacity:${Math.floor(p*10)%2}'>|</span></span><span style='color:#2563eb'>Post</span></div>"
                    + "    <div class='sub' style='margin-top:16px;color:#fff;font-weight:700'>${esc(sc.narration.slice(0,85))}</div></div>`;"
                    + "}"
                    + "function renderWarningHazard(sc,p,eOut){"
                    + "  const pulse=(1+Math.sin(p*18)*0.06).toFixed(3);"
                    + "  return `<div class='hazardBand' style='top:92px'></div><div class='pillTag' style='background:#ef444433;border-color:#ef4444;color:#fca5a5'>${esc(sc.badge)}</div>"
                    + "  <div style='transform:scale(${pulse})'>"
                    + "    <svg viewBox='0 0 140 120' style='width:150px;height:130px;display:block;margin:8px auto'>"
                    + "      <polygon points='70,10 130,110 10,110' fill='#fbbf24' stroke='#111827' stroke-width='6' stroke-linejoin='round'/>"
                    + "      <text x='70' y='92' text-anchor='middle' fill='#111827' font-size='56' font-weight='900'>!</text>"
                    + "    </svg></div>"
                    + "  <div class='topHook' style='margin-top:10px;opacity:${eOut}'>${esc(sc.subtitle||DATA.title)}</div>"
                    + "  <div class='sub' style='text-align:center;max-width:85%'>${esc(sc.narration.slice(0,95))}</div>"
                    + "  <div class='hazardBand' style='bottom:145px'></div>`;"
                    + "}"
                    + "function buildSceneHtml(sc,p,eOut,t){"
                    + "  const r=sc.recipe||'hero_spotlight';"
                    + "  const stk=sc.sticker?`<img src='${sc.sticker}' style='position:absolute;top:76px;right:24px;width:96px;height:96px;object-fit:contain;border-radius:18px;background:rgba(4,8,20,.6);border:1.5px solid ${DATA.cAcc}88;box-shadow:0 12px 26px rgba(0,0,0,.55);z-index:24'/>`:'';"
                    + "  if(r==='documentary_cut')return stk+renderDocumentaryCut(sc,p,eOut);"
                    + "  if(r==='kinetic_hook_split')return stk+renderKineticHookSplit(sc,p,eOut);"
                    + "  if(r==='phone_hud_orb')return stk+renderPhoneHud(sc,p,eOut,t);"
                    + "  if(r==='dot_matrix_100')return stk+renderDotMatrix(sc,p,eOut);"
                    + "  if(r==='progress_ring')return stk+renderProgressRing(sc,p,eOut);"
                    + "  if(r==='node_network')return stk+renderNodeNetwork(sc,p,eOut);"
                    + "  if(r==='split_compare')return stk+renderSplitCompare(sc,p,eOut);"
                    + "  if(r==='growth_bar_chart')return stk+renderGrowthBars(sc,p,eOut);"
                    + "  if(r==='social_follow_cta')return stk+renderSocialFollowCta(sc,p,eOut);"
                    + "  if(r==='warning_hazard')return stk+renderWarningHazard(sc,p,eOut);"
                    + "  const shX=-50+(p*190);let body='';"
                    + "  if(r==='metric_counter'){"
                    + "    const raw=sc.stat||'100%';const m=raw.match(/([0-9]+(?:\\.[0-9]+)?)/);const num=m?parseFloat(m[1]):100;"
                    + "    const pfx=raw.slice(0,m?m.index:0);const sfx=m?raw.slice(m.index+m[1].length):'';"
                    + "    const v=Math.round(num*Math.min(1,easeOut(Math.min(1,p*1.65))));"
                    + "    const dash=Math.round(280*(1-Math.min(1,p*1.5)));"
                    + "    body=`<div class='statVal'>${esc(pfx)}${v}${esc(sfx)}</div><div class='h1' style='margin-top:8px;font-size:32px'>${esc(sc.subtitle)}</div>"
                    + "      <svg viewBox='0 0 300 68' style='width:100%;height:56px;margin-top:14px'><path d='M8,58 C75,54 115,24 165,30 C215,36 245,10 292,8' fill='none' stroke='${DATA.cAcc}' stroke-width='4.5' stroke-linecap='round' stroke-dasharray='320' stroke-dashoffset='${dash}'/></svg>`;"
                    + "  }else if(r==='bento_stagger'){"
                    + "    const pts=sc.narration.split(/[,;.।]/).map(x=>x.trim()).filter(Boolean).slice(0,4);if(!pts.length)pts.push(sc.subtitle||DATA.title);"
                    + "    body=`<div class='h1' style='font-size:34px'>${esc(sc.subtitle)}</div><div class='bento'>`+pts.map((pt,k)=>{const tp=easeOut((p*2.6)-(k*0.20));return `<div class='tile' style='opacity:${tp};transform:translate3d(0,${(1-tp)*22}px,0)'><div class='tileChk'>✓</div><div style='font-size:19px;font-weight:700;color:#f1f5f9'>${esc(pt.slice(0,68))}</div></div>`;}).join('')+`</div>`;"
                    + "  }else if(r==='terminal_code'){"
                    + "    const txt=sc.narration||sc.subtitle;const showLen=Math.max(4,Math.round(txt.length*Math.min(1,p*1.45)));"
                    + "    body=`<div class='h1' style='font-size:30px'>${esc(sc.subtitle)}</div><div class='term'><div class='dots'><span style='background:#ef4444'></span><span style='background:#f59e0b'></span><span style='background:#22c55e'></span></div><div><span style='color:${DATA.cAcc}'>$ jarvis-os</span> --run --mcp</div><div style='margin-top:8px;color:#34d399'>✓ ${esc(txt.slice(0,showLen))}<span style='opacity:${(Math.floor(p*12)%2)?1:0}'>_</span></div></div>`;"
                    + "  }else if(r==='finale_group'){"
                    + "    const cards=DATA.scenes.slice(0,3);"
                    + "    body=`<div class='h1' style='text-align:center'>${esc(sc.subtitle||DATA.title)}</div><div class='fan'>`+cards.map((c,k)=>{const ang=(k-1)*5*eOut;return `<div class='fanCard' style='transform:translate3d(0,${(1-eOut)*28}px,0) rotate(${ang}deg)'><div style='font-size:13px;font-weight:800;color:${DATA.cAcc}'>${esc(c.badge)}</div><div style='margin-top:6px;font-size:15px;font-weight:700'>${esc((c.subtitle||'').slice(0,26))}</div></div>`;}).join('')+`</div><div class='sub' style='text-align:center;color:${DATA.cAcc};font-weight:800'>START NOW →</div>`;"
                    + "  }else{"
                    + "    body=`<div class='h1'>${esc(sc.subtitle||DATA.title)}</div><div class='sub'>${esc(sc.narration.slice(0,115))}</div>`;"
                    + "  }"
                    + "  return `<div class='cardShell' style='opacity:${Math.min(1,eOut*1.4)};transform:translate3d(0,${(1-eOut)*26}px,0) scale(${0.94+0.06*eOut})'><div class='sheen' style='left:${shX}%'></div><div class='pillTag' style='margin-bottom:10px'>${esc(sc.badge)}</div>${body}</div>`;"
                    + "}"
                    + "window.__seekTo=function(tSec,energy,wordIdx){"
                    + "  window.__manualSeek=true;const t=Math.max(0,tSec||0);const e=Math.max(0,Math.min(1,energy||0));"
                    + "  document.getElementById('progBar').style.width=Math.min(100,(t/DATA.total)*100).toFixed(2)+'%';"
                    + "  document.getElementById('bgGrid').style.transform=`translate3d(0,${(-t*22)%44}px,0)`;"
                    + "  document.getElementById('bgAura').style.transform=`scale(${(1+e*0.18).toFixed(3)})`;"
                    + "  document.getElementById('ptSvg').innerHTML=drawParticles(t);"
                    + "  let sIdx=0;for(let i=0;i<DATA.scenes.length;i++){if(t>=DATA.scenes[i].start)sIdx=i;}"
                    + "  const sc=DATA.scenes[sIdx]||DATA.scenes[0];const elapsed=t-sc.start;const p=Math.max(0,Math.min(1,elapsed/sc.dur));const eOut=easeOut(Math.min(1,elapsed/0.34));"
                    + "  const wl=document.getElementById('wipeLayer');"
                    + "  if(sIdx>0&&elapsed<0.24){const wt=elapsed/0.24;wl.style.display='block';"
                    + "    if(sc.transition==='diagonal_wipe'){const xp=(-35+wt*175).toFixed(1);wl.style.background=`linear-gradient(110deg,transparent ${xp}%,${DATA.cAcc} ${(parseFloat(xp)+4)}%,${DATA.cAcc} ${(parseFloat(xp)+14)}%,transparent ${(parseFloat(xp)+18)}%)`;}"
                    + "    else if(sc.transition==='circle_iris'){wl.style.background=`radial-gradient(circle,${DATA.cAcc}44 0%,transparent ${(wt*90).toFixed(1)}%)`;}"
                    + "    else{wl.style.background=`linear-gradient(0deg,${DATA.cAcc}55 ${(100-wt*100).toFixed(1)}%,transparent ${(105-wt*100).toFixed(1)}%)`;}}"
                    + "  else{wl.style.display='none';}"
                    + "  document.getElementById('brandPill').innerHTML=`<span class='brandDot'></span> JARVIS OS // ${esc((sc.badge||'CORE').slice(0,14).toUpperCase())}`;document.getElementById('stepPill').textContent=`${sIdx+1} / ${DATA.scenes.length} · ${(sc.stat||'100%')}`;"
                    + "  const bgW=(sc.subtitle||DATA.title||'JARVIS').trim().split(/\\s+/)[0]||'JARVIS';document.getElementById('bgWord').textContent=bgW.slice(0,10);"
                    + "  const hero=document.getElementById('heroSlot');"
                    + "  const punch=elapsed<0.16?(1.055-(elapsed/0.16)*0.055):(1+e*0.025);"
                    + "  const shakeX=elapsed<0.12?Math.sin(elapsed*110)*4:0;"
                    + "  hero.style.transform=`translate3d(${shakeX.toFixed(1)}px,0,0) scale(${punch.toFixed(4)})`;"
                    + "  hero.innerHTML=buildSceneHtml(sc,p,eOut,t);"
                    + "  let ws=DATA.words||[];"
                    + "  if(!ws.length){const tk=(sc.narration||sc.subtitle||'').trim().split(/\\s+/).filter(Boolean);"
                    + "    const step=sc.dur/Math.max(1,tk.length);ws=tk.map((w,k)=>({w,s:sc.start+k*step,e:sc.start+(k+1)*step}));}"
                    + "  let wi=(wordIdx!=null&&wordIdx>=0)?wordIdx:-1;"
                    + "  if(wi<0&&ws.length){for(let i=0;i<ws.length;i++){if(t>=ws[i].s-0.04&&t<=ws[i].e+0.08){wi=i;break;}if(ws[i].s<=t)wi=i;}}"
                    + "  const capEl=document.getElementById('capPill');"
                    + "  if(ws.length&&wi>=0){const st=Math.floor(wi/3)*3;const en=Math.min(ws.length,st+3);const cKey=st+':'+wi;"
                    + "    if(window._lastCapKey!==cKey){window._lastCapKey=cKey;capEl.innerHTML=ws.slice(st,en).map((o,k)=>`<span class='${(st+k)===wi?'wOn':'wOff'}'>${esc(o.w)}</span>`).join(' ');}}"
                    + "  else{const sKey='S:'+sIdx;if(window._lastCapKey!==sKey){window._lastCapKey=sKey;capEl.innerHTML=`<span class='wOff'>${esc(sc.subtitle)}</span>`;}}"
                    + "};"
                    + "let _t0=performance.now();window.__seekTo(0,0.2,-1);"
                    + "function _tick(now){if(window.__manualSeek)return;const t=((now-_t0)/1000)%DATA.total;window.__seekTo(t,0.35,-1);requestAnimationFrame(_tick);}"
                    + "setTimeout(()=>{if(!window.__manualSeek)requestAnimationFrame(_tick);},180);"
                    + "</script></body></html>";
        } catch (Throwable t) {
            return "";
        }
    }

    public static String resolveRecipe(StoryScript script, StoryScript.Scene sc, int idx, int total,
                                        int seed, String prevRecipe, Set<String> usedRecipes) {
        if (sc.recipe != null && !sc.recipe.trim().isEmpty()) {
            String explicit = sc.recipe.trim().toLowerCase(Locale.US);
            for (String valid : DIVERSE_CYCLE) {
                if (valid.equals(explicit)) return explicit;
            }
        }
        String txt = ((sc.subtitle != null ? sc.subtitle : "") + " " + (sc.narration != null ? sc.narration : "")).toLowerCase(Locale.US);
        String cand = "";
        if (idx == total - 1 && total >= 3) {
            cand = txt.contains("follow") || txt.contains("comment") || txt.contains("join") ? "social_follow_cta" : "finale_group";
        } else if (idx == 0) {
            cand = "phone_hud_orb";
        } else if (txt.contains("follow") || txt.contains("comment") || txt.contains("subscribe")) {
            cand = "social_follow_cta";
        } else if (txt.contains("failover") || txt.contains("switch") || txt.contains("vs ") || txt.contains("before")) {
            cand = "split_compare";
        } else if (txt.contains("warning") || txt.contains("rule") || txt.contains("alert") || txt.contains("lekin") || txt.contains("nahi")) {
            cand = "warning_hazard";
        } else if (txt.contains("limit") || txt.contains("%") || txt.contains("circle") || txt.contains("000")) {
            cand = "progress_ring";
        } else if (txt.contains("group") || txt.contains("team") || txt.contains("network") || txt.contains("connect") || txt.contains("mcp")) {
            cand = "node_network";
        } else if (txt.contains("grow") || txt.contains("profit") || txt.contains("chart") || txt.contains("fast") || txt.contains("tarakki")) {
            cand = "growth_bar_chart";
        } else if (txt.contains("code") || txt.contains("api") || txt.contains("terminal") || txt.contains("python") || script.contentFormat == StoryScript.FORMAT_TECH) {
            cand = "terminal_code";
        } else if (txt.matches(".*\\b[0-9]{1,4}(?:\\.[0-9]+)?\\s*(?:%|x|k|m|cr|rs|\\$|₹|\\+)?\\b.*")) {
            cand = "metric_counter";
        }
        if (cand.isEmpty() || cand.equals(prevRecipe) || (usedRecipes.contains(cand) && idx < total - 1)) {
            for (int off = 0; off < DIVERSE_CYCLE.length; off++) {
                String pick = DIVERSE_CYCLE[(idx + seed + off) % (DIVERSE_CYCLE.length - 1)];
                if (!pick.equals(prevRecipe) && !usedRecipes.contains(pick)) return pick;
            }
            return DIVERSE_CYCLE[(idx + seed) % (DIVERSE_CYCLE.length - 1)];
        }
        return cand;
    }

    private static String extractNumericStat(String txt) {
        if (txt == null) return "100%";
        Matcher m = Pattern.compile("([\\$₹]?\\s?[0-9]{1,5}(?:[,\\.][0-9]+)?\\s*(?:%|x|X|K|M|CR|Rs|\\+)?)").matcher(txt);
        while (m.find()) {
            String tok = m.group(1).trim();
            if (tok.length() >= 2) return tok;
        }
        return "10x";
    }

    private static String toHex(int col) {
        return String.format(Locale.US, "#%02X%02X%02X", Color.red(col), Color.green(col), Color.blue(col));
    }
}
