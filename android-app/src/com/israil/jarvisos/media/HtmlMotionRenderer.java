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
            {"#040814", "#101A3A", "#22D3EE", "#A855F7"}, // Cyber Cyan + Violet
            {"#12040B", "#2D0A1B", "#FB7185", "#F59E0B"}, // Crimson Hero + Amber
            {"#040D12", "#0B2930", "#34D399", "#38BDF8"}, // Emerald Matrix + Sky
            {"#0B071A", "#261248", "#C084FC", "#F472B6"}, // Indigo Creator Pop
            {"#0F0A04", "#291D06", "#FBBF24", "#FB923C"}, // Thunder Gold HUD
            {"#060918", "#161B38", "#38BDF8", "#818CF8"}, // Neon Frost Studio
    };

    private static final String[] DIVERSE_CYCLE = {
            "phone_hud_orb", "dot_matrix_100", "progress_ring", "growth_bar_chart",
            "node_network", "terminal_code", "bento_stagger", "metric_counter",
            "warning_hazard", "social_follow_cta", "kinetic_hook_split", "documentary_cut",
            "hero_spotlight", "finale_group"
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
                wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
                wv.setBackgroundColor(transparentBg ? Color.TRANSPARENT : Color.parseColor("#040814"));
                WebSettings ws = wv.getSettings();
                ws.setJavaScriptEnabled(true);
                ws.setDomStorageEnabled(true);
                ws.setUseWideViewPort(false);
                ws.setLoadWithOverviewMode(false);
                wv.setWebViewClient(new WebViewClient() {
                    @Override
                    public void onPageFinished(WebView view, String url) {
                        if (pageFinished.compareAndSet(false, true)) {
                            view.postDelayed(loadLatch::countDown, 120L);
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
        int capHits = 0;
        int heroHits = 0;
        int bgCol = bmp.getPixel(4, 4);
        for (int xi = 1; xi <= 7; xi++) {
            int px = Math.min(w - 1, (w * xi) / 8);
            int pCap = bmp.getPixel(px, Math.min(h - 1, (int) (h * 0.87f)));
            int pHero = bmp.getPixel(px, Math.min(h - 1, (int) (h * 0.45f)));
            if (transparentOverlay) {
                if (Color.alpha(pCap) > 18) capHits++;
                if (Color.alpha(pHero) > 18) heroHits++;
            } else {
                if (pCap != bgCol) capHits++;
                if (pHero != bgCol) heroHits++;
            }
        }
        return (capHits + heroHits) >= 2;
    }

    public boolean renderFrame(Canvas dstCanvas, float tSec, float energy, int activeWordIdx) {
        if (!ready || failed || webView == null || dstCanvas == null || overlayBmp == null || overlayCanvas == null) {
            return false;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean drawn = new AtomicBoolean(false);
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
            try {
                wv.evaluateJavascript(js, val -> {
                    Runnable captureRun = () -> {
                        try {
                            overlayBmp.eraseColor(Color.TRANSPARENT);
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
                    wv.postDelayed(captureRun, 16L);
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
                    + ".progWrap{position:absolute;top:0;left:0;right:0;height:5px;background:rgba(255,255,255,.12);z-index:30}"
                    + ".progBar{height:100%;width:0%;background:linear-gradient(90deg," + cAcc + "," + cSec + ")}"
                    + ".hudTop{position:absolute;top:" + (portrait ? 34 : 20) + "px;left:28px;right:28px;display:flex;justify-content:space-between;align-items:center;z-index:25}"
                    + ".brandPill{padding:8px 15px;border-radius:999px;background:rgba(8,12,24,.78);border:1px solid " + cAcc + "66;font-size:" + (portrait ? 17 : 15) + "px;font-weight:800;letter-spacing:.7px;color:" + cAcc + "}"
                    + ".stepPill{padding:7px 14px;border-radius:999px;background:rgba(255,255,255,.08);font-size:" + (portrait ? 15 : 14) + "px;font-weight:700;color:#cbd5e1}"
                    + ".hero{position:absolute;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center;padding:" + (portrait ? "96px 32px 190px" : "66px 68px 128px") + ";z-index:10}"
                    + ".topHook{font-size:" + (portrait ? 44 : 40) + "px;font-weight:900;text-align:center;line-height:1.12;letter-spacing:-.8px;margin-bottom:18px;text-transform:uppercase;text-shadow:0 8px 28px rgba(0,0,0,.55)}"
                    + ".pillTag{display:inline-block;padding:7px 18px;border-radius:999px;background:" + cAcc + "24;border:1px solid " + cAcc + "88;color:" + cAcc + ";font-size:15px;font-weight:900;letter-spacing:1.2px;text-transform:uppercase;margin-bottom:14px}"
                    + ".cardShell{position:relative;width:100%;max-width:" + (portrait ? 620 : 880) + "px;border-radius:28px;overflow:hidden;"
                    + "background:linear-gradient(155deg,rgba(14,22,42,.93),rgba(6,10,22,.97));border:1.5px solid " + cAcc + "88;"
                    + "box-shadow:0 24px 64px rgba(0,0,0,.6),0 0 38px " + cAcc + "22;padding:" + (portrait ? "30px 26px" : "24px 32px") + "}"
                    + ".sheen{position:absolute;top:-30%;left:-60%;width:44%;height:160%;background:linear-gradient(90deg,transparent,rgba(255,255,255,.15),transparent);transform:skewX(-22deg);pointer-events:none}"
                    + ".phoneShell{position:relative;width:" + (portrait ? 410 : 340) + "px;max-width:86vw;border-radius:40px;padding:18px 18px 22px;"
                    + "background:linear-gradient(180deg,#0b1224,#050814);border:3px solid rgba(255,255,255,.22);box-shadow:0 28px 70px rgba(0,0,0,.7),0 0 42px " + cAcc + "36;overflow:hidden}"
                    + ".notch{width:96px;height:14px;border-radius:999px;background:#020617;margin:0 auto 14px;border:1px solid rgba(255,255,255,.12)}"
                    + ".statVal{font-size:" + (portrait ? 78 : 70) + "px;font-weight:900;font-variant-numeric:tabular-nums;letter-spacing:-1.8px;color:" + cAcc + ";line-height:1.0}"
                    + ".h1{font-size:" + (portrait ? 40 : 36) + "px;line-height:1.15;font-weight:900;letter-spacing:-0.6px;color:#ffffff}"
                    + ".sub{margin-top:10px;font-size:" + (portrait ? 21 : 19) + "px;line-height:1.38;color:#cbd5e1;font-weight:500}"
                    + ".bento{display:flex;flex-direction:column;gap:11px;margin-top:14px}"
                    + ".tile{display:flex;align-items:center;gap:12px;padding:13px 16px;border-radius:16px;background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.12)}"
                    + ".tileDot{width:12px;height:12px;border-radius:50%;background:" + cAcc + ";box-shadow:0 0 12px " + cAcc + ";flex-shrink:0}"
                    + ".term{margin-top:8px;padding:16px;border-radius:16px;background:#020617;border:1px solid #1e293b;font-family:ui-monospace,SFMono-Regular,Consolas,monospace;font-size:" + (portrait ? 18 : 17) + "px;line-height:1.5;color:#e2e8f0}"
                    + ".dots{display:flex;gap:7px;margin-bottom:10px}.dots span{width:10px;height:10px;border-radius:50%;display:inline-block}"
                    + ".fan{display:flex;gap:12px;margin-top:16px;justify-content:center}.fanCard{flex:1;padding:14px 10px;border-radius:18px;background:rgba(255,255,255,.07);border:1px solid " + cAcc + "66;text-align:center}"
                    + ".hazardBand{position:absolute;left:-40px;right:-40px;height:28px;background:repeating-linear-gradient(-45deg,#fbbf24,#fbbf24 18px,#111827 18px,#111827 36px)}"
                    + ".wipeLayer{position:absolute;inset:0;pointer-events:none;z-index:22;display:none}"
                    + ".capWrap{position:absolute;left:20px;right:20px;bottom:" + (portrait ? 54 : 24) + "px;display:flex;flex-direction:column;align-items:center;gap:6px;z-index:26}"
                    + ".capPill{padding:4px 10px;text-align:center;font-size:" + (portrait ? 54 : 44) + "px;font-weight:950;line-height:1.1;max-width:96%;letter-spacing:-0.8px}"
                    + ".wOn{display:inline-block;color:#FFFFFF;background:rgba(4,12,28,.9);border:2.5px solid " + cAcc + ";border-radius:14px;padding:3px 12px;transform:scale(1.08);text-shadow:0 6px 20px rgba(0,0,0,.95);box-shadow:0 0 22px " + cAcc + "66;margin:0 5px}"
                    + ".wOff{display:inline-block;color:#e2e8f0;-webkit-text-stroke:3px #020617;paint-order:stroke fill;text-shadow:0 6px 18px rgba(0,0,0,.92);margin:0 5px}"
                    + ".bgWord{position:absolute;left:50%;top:42%;transform:translate(-50%,-50%);font-size:" + (portrait ? 150 : 130) + "px;font-weight:950;letter-spacing:4px;color:rgba(255,255,255,.04);white-space:nowrap;pointer-events:none;z-index:1;text-transform:uppercase}"
                    + ".wm{font-size:13px;font-weight:800;letter-spacing:2px;color:rgba(255,255,255,.48);text-shadow:0 2px 6px rgba(0,0,0,.8)}"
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
                    + "  let s='';const pts=18;for(let i=0;i<pts;i++){"
                    + "    const px=((Math.sin(i*1.9+t*.28)*.42+.5)*DATA.w).toFixed(1);"
                    + "    const py=(((i*73+t*44)%DATA.h)).toFixed(1);"
                    + "    const r=(2.5+(i%4)*1.4).toFixed(1);"
                    + "    const col=(i%2===0)?DATA.cAcc:DATA.cSec;"
                    + "    s+=`<circle cx='${px}' cy='${py}' r='${r}' fill='${col}' opacity='0.34'/>`;"
                    + "  }return s;"
                    + "}"
                    + "function renderPhoneHud(sc,p,eOut,t){"
                    + "  const rot1=(t*52)%360,rot2=-(t*36)%360;"
                    + "  const bars=[.3,.6,.9,.5,.8,.4,.95,.65,.45,.75].map((v,k)=>{const bh=Math.round(12+28*Math.abs(Math.sin(t*7+k*0.9))*v);return `<rect x='${42+k*20}' y='${214-bh/2}' width='10' height='${bh}' rx='5' fill='${k%2?DATA.cSec:DATA.cAcc}'/>`;}).join('');"
                    + "  const pills=['ON','QUIET','SHAKE'];const act=Math.floor(p*3)%3;"
                    + "  const pillHtml=pills.map((lb,k)=>`<span style='padding:5px 12px;border-radius:999px;font-size:12px;font-weight:800;background:${k===act?DATA.cAcc:'rgba(255,255,255,.08)'};color:${k===act?'#040814':'#cbd5e1'}'>${lb}</span>`).join('');"
                    + "  return `<div class='topHook' style='opacity:${eOut};transform:translate3d(0,${(1-eOut)*18}px,0)'>${esc(sc.subtitle||DATA.title)}</div>"
                    + "  <div class='phoneShell' style='opacity:${eOut};transform:scale(${0.92+0.08*eOut})'><div class='notch'></div>"
                    + "    <svg viewBox='0 0 280 245' style='width:100%;height:auto;display:block'>"
                    + "      <circle cx='140' cy='102' r='74' fill='none' stroke='${DATA.cAcc}' stroke-width='3' stroke-dasharray='16 9' transform='rotate(${rot1} 140 102)' opacity='.85'/>"
                    + "      <circle cx='140' cy='102' r='54' fill='none' stroke='${DATA.cSec}' stroke-width='4' stroke-dasharray='10 8' transform='rotate(${rot2} 140 102)' opacity='.9'/>"
                    + "      <circle cx='140' cy='102' r='28' fill='${DATA.cAcc}' opacity='.26'/><circle cx='140' cy='102' r='16' fill='${DATA.cAcc}'/>"
                    + "      <text x='140' y='168' text-anchor='middle' fill='#fff' font-size='13' font-weight='800' letter-spacing='2'>${esc(sc.badge)}</text>"
                    + "      ${bars}"
                    + "    </svg>"
                    + "    <div style='display:flex;gap:6px;justify-content:center;margin:8px 0'>${pillHtml}</div>"
                    + "    <div style='margin-top:8px;padding:10px 12px;border-radius:14px;background:rgba(255,255,255,.07);border:1px solid ${DATA.cAcc}55;font-size:14px;color:#e2e8f0'>${esc(sc.narration.slice(0,78))}</div>"
                    + "  </div>`;"
                    + "}"
                    + "function renderDotMatrix(sc,p,eOut){"
                    + "  const raw=sc.stat||'100+';const m=raw.match(/([0-9]+(?:\\.[0-9]+)?)/);const num=m?parseFloat(m[1]):100;"
                    + "  const pfx=raw.slice(0,m?m.index:0);const sfx=m?raw.slice(m.index+m[1].length):'';"
                    + "  const prog=Math.min(1,easeOut(p*1.55));const curV=Math.round(num*prog);const lit=Math.max(8,Math.round(100*prog));"
                    + "  let dots='';for(let r=0;r<10;r++){for(let c=0;c<10;c++){const idx=r*10+c;const on=idx<lit;const col=idx<25?DATA.cAcc:(on?DATA.cSec:'rgba(255,255,255,.14)');"
                    + "    dots+=`<circle cx='${22+c*28}' cy='${18+r*22}' r='9' fill='${col}' opacity='${on?0.98:0.45}'/>`;}}"
                    + "  return `<div class='pillTag'>${esc(sc.badge)}</div>"
                    + "  <div class='statVal' style='text-align:center'>${esc(pfx)}${curV}${esc(sfx)}</div>"
                    + "  <div class='cardShell' style='margin-top:16px;opacity:${eOut};transform:translate3d(0,${(1-eOut)*22}px,0)'>"
                    + "    <svg viewBox='0 0 300 236' style='width:100%;height:auto;display:block'>${dots}</svg>"
                    + "    <div class='h1' style='margin-top:10px;text-align:center;font-size:28px'>${esc(sc.subtitle||DATA.title)}</div>"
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
                    + "  const prog=Math.min(1,easeOut(p*1.55));let spokes='',sats='',pulses='';const count=8;"
                    + "  const cols=[DATA.cAcc,DATA.cSec,'#34d399','#fbbf24','#f472b6','#38bdf8','#a78bfa','#fb7185'];"
                    + "  const ph=(p*2.6)%1.0;"
                    + "  for(let k=0;k<count;k++){const ang=(k/count)*Math.PI*2-Math.PI/2;const dist=96*prog;const sx=150+dist*Math.cos(ang),sy=130+dist*Math.sin(ang);"
                    + "    const px=150+dist*ph*Math.cos(ang),py=130+dist*ph*Math.sin(ang);"
                    + "    spokes+=`<line x1='150' y1='130' x2='${sx.toFixed(1)}' y2='${sy.toFixed(1)}' stroke='rgba(255,255,255,.45)' stroke-width='2.5'/>`;"
                    + "    pulses+=`<circle cx='${px.toFixed(1)}' cy='${py.toFixed(1)}' r='4.2' fill='#fff' opacity='${prog>0.4?(1-ph*0.6).toFixed(2):0}'/>`;"
                    + "    sats+=`<circle cx='${sx.toFixed(1)}' cy='${sy.toFixed(1)}' r='16' fill='${cols[k]}' stroke='#fff' stroke-width='2.5' opacity='${prog}'/>`;}"
                    + "  return `<div class='pillTag'>${esc(sc.badge)}</div>"
                    + "  <svg viewBox='0 0 300 260' style='width:min(84vw,380px);height:auto'>"
                    + "    <circle cx='150' cy='130' r='96' fill='none' stroke='${DATA.cAcc}44' stroke-width='2' stroke-dasharray='6 6'/>"
                    + "    ${spokes}${pulses}${sats}"
                    + "    <circle cx='150' cy='130' r='34' fill='${DATA.cAcc}'/><text x='150' y='136' text-anchor='middle' fill='#040814' font-size='14' font-weight='900'>CORE</text>"
                    + "  </svg><div class='topHook' style='margin-top:8px;font-size:32px'>${esc(sc.subtitle||DATA.title)}</div>`;"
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
                    + "    const pts=sc.narration.split(/[,;.।]/).map(x=>x.trim()).filter(Boolean).slice(0,3);if(!pts.length)pts.push(sc.subtitle||DATA.title);"
                    + "    body=`<div class='h1' style='font-size:34px'>${esc(sc.subtitle)}</div><div class='bento'>`+pts.map((pt,k)=>{const tp=easeOut((p*2.6)-(k*0.24));return `<div class='tile' style='opacity:${tp};transform:translate3d(0,${(1-tp)*22}px,0)'><div class='tileDot'></div><div style='font-size:19px;font-weight:700'>${esc(pt.slice(0,72))}</div></div>`;}).join('')+`</div>`;"
                    + "  }else if(r==='terminal_code'){"
                    + "    const txt=sc.narration||sc.subtitle;const showLen=Math.max(4,Math.round(txt.length*Math.min(1,p*1.45)));"
                    + "    body=`<div class='h1' style='font-size:32px'>${esc(sc.subtitle)}</div><div class='term'><div class='dots'><span style='background:#ef4444'></span><span style='background:#f59e0b'></span><span style='background:#22c55e'></span></div><div><span style='color:${DATA.cAcc}'>$ jarvis</span> run --motion</div><div style='margin-top:6px;color:#93c5fd'>&gt; ${esc(txt.slice(0,showLen))}<span style='opacity:${(Math.floor(p*12)%2)?1:0}'>_</span></div></div>`;"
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
                    + "  document.getElementById('brandPill').textContent='• ' + DATA.title.slice(0,24).toUpperCase();document.getElementById('stepPill').textContent=sc.badge||`${sIdx+1} / ${DATA.scenes.length}`;"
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
            cand = (txt.contains("jarvis") || txt.contains("app") || txt.contains("mode") || txt.contains("voice"))
                    ? "phone_hud_orb"
                    : (txt.matches(".*\\b[0-9]{1,5}\\b.*") ? "dot_matrix_100" : "hero_spotlight");
        } else if (txt.contains("follow") || txt.contains("comment") || txt.contains("subscribe")) {
            cand = "social_follow_cta";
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
