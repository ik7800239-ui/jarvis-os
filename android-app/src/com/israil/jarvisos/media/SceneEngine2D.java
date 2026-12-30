package com.israil.jarvisos.media;

import android.graphics.Bitmap;
import android.graphics.Camera;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Procedural 3D perspective animation, AI depth parallax, and thumbnail rendering engine for JarvisOS Media.
 */
public class SceneEngine2D {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint layoutPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private final Camera cam3d = new Camera();
    private final Matrix camMatrix = new Matrix();

    private void prepLayoutPaint(int color, float textSizePx, Typeface tf) {
        layoutPaint.reset();
        layoutPaint.setAntiAlias(true);
        layoutPaint.setColor(color);
        layoutPaint.setTextSize(textSizePx);
        layoutPaint.setTypeface(tf);
        layoutPaint.setTextAlign(Paint.Align.LEFT);
    }

    public void drawFrame(
        Canvas c,
        int w,
        int h,
        StoryScript script,
        int sceneIdx,
        float sceneProgress,
        float globalTimeSec,
        float audioEnergy
    ) {
        drawFrame(c, w, h, script, sceneIdx, sceneProgress, globalTimeSec, audioEnergy, null);
    }

    public void drawFrame(
        Canvas c,
        int w,
        int h,
        StoryScript script,
        int sceneIdx,
        float sceneProgress,
        float globalTimeSec,
        float audioEnergy,
        Bitmap customBackdrop
    ) {
        drawFrame(c, w, h, script, sceneIdx, sceneProgress, globalTimeSec, audioEnergy, customBackdrop, null, null);
    }

    public void drawFrame(
        Canvas c,
        int w,
        int h,
        StoryScript script,
        int sceneIdx,
        float sceneProgress,
        float globalTimeSec,
        float audioEnergy,
        Bitmap customBackdrop,
        Bitmap prevSceneFrame,
        List<EdgeTtsV2.WordTiming> timelineWords
    ) {
        if (script == null || script.scenes.isEmpty()) return;
        int idx = Math.max(0, Math.min(sceneIdx, script.scenes.size() - 1));
        StoryScript.Scene scene = script.scenes.get(idx);

        float scale = Math.min(w, h) / 720f;
        float energy = Math.max(0f, Math.min(1f, audioEnergy));
        VideoStyleCloner.StyleBlueprint bp = script.blueprint;

        String trStyle = (bp != null && bp.transitionStyle != null && !bp.transitionStyle.isEmpty())
                ? bp.transitionStyle : (idx % 4 == 0 ? "zoom_punch" : (idx % 4 == 1 ? "whip_left" : (idx % 4 == 2 ? "circle_iris" : "bottom_wipe")));
        float trDur = 0.28f;
        float sceneElapsed = Math.max(0f, sceneProgress * Math.max(1.2f, bp != null ? bp.cutCadenceSec : 2.0f));
        float trT = (idx > 0 && prevSceneFrame != null && !prevSceneFrame.isRecycled() && sceneElapsed < trDur)
                ? Math.max(0f, Math.min(1f, sceneElapsed / trDur)) : 1f;
        float ease = 1f - (1f - trT) * (1f - trT) * (1f - trT);
        boolean clipRevealTransition = trT < 1f && ("circle_iris".equals(trStyle) || "bottom_wipe".equals(trStyle));
        if (clipRevealTransition) {
            paint.reset();
            paint.setFilterBitmap(true);
            c.drawBitmap(prevSceneFrame, 0f, 0f, paint);
        }

        c.save();
        if (trT < 1f && "circle_iris".equals(trStyle)) {
            path.reset();
            float maxR = (float) Math.hypot(w * 0.5f, h * 0.5f) * 1.05f;
            path.addCircle(w * 0.5f, h * 0.5f, Math.max(8f, maxR * ease), Path.Direction.CW);
            c.clipPath(path);
        } else if (trT < 1f && "bottom_wipe".equals(trStyle)) {
            c.clipRect(0f, h * (1f - ease), w, h);
        } else if (trT < 1f && "whip_left".equals(trStyle)) {
            c.translate(w * (1f - ease), 0f);
        } else if (trT < 1f && "zoom_punch".equals(trStyle)) {
            float sc = 1.15f - 0.15f * ease;
            c.scale(sc, sc, w * 0.5f, h * 0.5f);
        }

        boolean hasCustomMedia = customBackdrop != null && !customBackdrop.isRecycled()
            && customBackdrop.getWidth() > 0 && customBackdrop.getHeight() > 0;

        if (hasCustomMedia) {
            drawKenBurnsBackdrop(c, w, h, customBackdrop, sceneProgress, idx, bp);
            c.drawColor(Color.argb(108, 7, 11, 20));
        } else {
            switch (script.theme) {
                case StoryScript.THEME_CYBER:
                    drawCyberBackground(c, w, h, scale, globalTimeSec, idx, energy);
                    break;
                case StoryScript.THEME_COSMIC:
                    drawCosmicBackground(c, w, h, scale, globalTimeSec, idx, energy);
                    break;
                case StoryScript.THEME_KINETIC:
                    drawKineticBackground(c, w, h, scale, globalTimeSec, idx, energy);
                    break;
                case StoryScript.THEME_3D_POLY:
                    draw3DPolyBackground(c, w, h, scale, globalTimeSec, idx, energy);
                    break;
                case StoryScript.THEME_3D_CITY:
                    draw3DCityBackground(c, w, h, scale, globalTimeSec, idx, energy);
                    break;
                case StoryScript.THEME_CARTOON:
                default:
                    drawCartoonBackground(c, w, h, scale, globalTimeSec, idx, sceneProgress);
                    break;
            }
            if (bp != null) {
                paint.reset();
                paint.setShader(new LinearGradient(0, 0, 0, h,
                        Color.argb(128, Color.red(bp.colorBgTop), Color.green(bp.colorBgTop), Color.blue(bp.colorBgTop)),
                        Color.argb(156, Color.red(bp.colorBgBottom), Color.green(bp.colorBgBottom), Color.blue(bp.colorBgBottom)),
                        Shader.TileMode.CLAMP));
                c.drawRect(0, 0, w, h, paint);
                paint.setShader(null);
            }

            boolean drawHero = bp == null || !"minimal_aesthetic".equals(bp.styleArchetype);
            if (drawHero) {
                float cx = w * 0.5f;
                float cy = (h > w) ? h * 0.44f : h * 0.46f;
                boolean useGlassPromo = bp != null && ("app_promo".equals(bp.styleArchetype)
                        || "viral_kinetic".equals(bp.styleArchetype)
                        || "dark_suspense".equals(bp.styleArchetype)
                        || "tech_hud".equals(bp.styleArchetype));
                if (useGlassPromo || script.theme == StoryScript.THEME_KINETIC
                        || script.theme == StoryScript.THEME_3D_POLY
                        || script.theme == StoryScript.THEME_3D_CITY) {
                    int acc = bp != null ? bp.colorAccent : Color.parseColor("#22D3EE");
                    drawShotcraftHero(c, w, h, cx, cy, scale, globalTimeSec, sceneProgress, script, idx, script.scenes.size(), acc, energy);
                } else if (script.theme == StoryScript.THEME_COSMIC) {
                    drawRocketAndAstronaut(c, cx, cy, scale, globalTimeSec, scene.mood, energy);
                } else if (script.theme == StoryScript.THEME_CYBER) {
                    drawCyberAvatar(c, cx, cy, scale, globalTimeSec, scene.mood, energy);
                } else {
                    drawCartoonHero(c, cx, cy, scale, globalTimeSec, scene.mood, energy, sceneProgress);
                }
            }
        }

        c.restore();

        // Blend outgoing previous scene cleanly for real cut transitions (whip_left | zoom_punch | cross_dissolve)
        if (trT < 1f && !clipRevealTransition) {
            paint.reset();
            paint.setFilterBitmap(true);
            if ("whip_left".equals(trStyle)) {
                c.save();
                c.translate(-w * ease, 0f);
                paint.setAlpha((int) Math.max(0, Math.min(255, (1f - ease * 0.4f) * 255f)));
                c.drawBitmap(prevSceneFrame, 0f, 0f, paint);
                c.restore();
            } else {
                paint.setAlpha((int) Math.max(0, Math.min(255, (1f - ease) * 235f)));
                c.drawBitmap(prevSceneFrame, 0f, 0f, paint);
            }
            paint.setAlpha(255);
        }

        drawCinemaVignette(c, w, h);

        boolean showParticles = (bp == null) || bp.showParticles;
        boolean showEqualizer = (bp != null) && bp.showEqualizer;
        boolean showHeader = (bp == null) || bp.showTopHeader || !"minimal_aesthetic".equals(bp.styleArchetype);

        if (showParticles) {
            draw3DDepthParticles(c, w, h, scale, globalTimeSec, energy, script.theme);
        }

        drawContentFormatOverlay(c, w, h, scale, script, idx, sceneProgress, globalTimeSec, energy);

        if (showEqualizer) {
            drawEqualizerBars(c, w, h, scale, globalTimeSec, energy, script.theme);
        }

        int accentCol = bp != null ? bp.colorAccent : Color.parseColor("#22D3EE");
        drawTopProgressHairline(c, w, scale, sceneProgress, idx, script.scenes.size(), accentCol);
        if (showHeader) {
            drawTopOverlay(c, w, h, scale, script.title, scene.badge, sceneProgress, idx, script.scenes.size(), accentCol);
        }

        String capMode = bp != null ? bp.captionStyle : "center_pop";
        if (!"none".equals(capMode)) {
            if (!drawKaraokeCaption(c, w, h, scale, globalTimeSec, timelineWords, capMode, accentCol)) {
                drawStyledCaption(c, w, h, scale, scene.subtitle, sceneProgress, capMode, accentCol);
            }
        }

        if (idx == 0 && sceneProgress < 0.06f) {
            int alpha = (int) ((1f - sceneProgress / 0.06f) * 120f);
            c.drawColor(Color.argb(Math.max(0, Math.min(255, alpha)), 6, 9, 18));
        }
    }

    private void drawContentFormatOverlay(
        Canvas c, int w, int h, float scale, StoryScript script, int idx, float p, float t, float energy
    ) {
        int fmt = script.contentFormat;
        if (fmt == StoryScript.FORMAT_STORY) return;

        float cx = w * 0.5f;
        float topY = h * 0.25f;

        if (fmt == StoryScript.FORMAT_FACTS) {
            int rank = Math.max(1, 4 - idx);
            paint.reset();
            paint.setAntiAlias(true);
            paint.setColor(Color.argb(210, 12, 24, 48));
            c.drawCircle(cx, topY, 44f * scale, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(5f * scale);
            paint.setColor(Color.parseColor("#F59E0B"));
            rect.set(cx - 44f * scale, topY - 44f * scale, cx + 44f * scale, topY + 44f * scale);
            c.drawArc(rect, -90f, 360f * (1f - p), false, paint);
            paint.setStyle(Paint.Style.FILL);
            textPaint.reset();
            textPaint.setAntiAlias(true);
            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(34f * scale);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            c.drawText("#" + rank, cx, topY + 12f * scale, textPaint);
        } else if (fmt == StoryScript.FORMAT_QUOTES) {
            paint.reset();
            paint.setAntiAlias(true);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3f * scale);
            paint.setColor(Color.argb(170, 245, 158, 11));
            float m = 42f * scale;
            rect.set(m, h * 0.22f, w - m, h * 0.72f);
            c.drawRoundRect(rect, 22f * scale, 22f * scale, paint);
            paint.setStyle(Paint.Style.FILL);
        } else if (fmt == StoryScript.FORMAT_TECH) {
            float barW = 28f * scale;
            float base = h * 0.68f;
            float startX = w * 0.14f;
            paint.reset();
            paint.setAntiAlias(true);
            for (int b = 0; b < 5; b++) {
                float bh = (40f + ((idx * 25f + b * 22f + (float) Math.sin(t * 4.0 + b) * 18f + energy * 55f) % 130f)) * scale;
                paint.setColor(b % 2 == 0 ? Color.argb(180, 34, 211, 238) : Color.argb(180, 124, 58, 237));
                rect.set(startX + b * (barW + 14f * scale), base - bh, startX + b * (barW + 14f * scale) + barW, base);
                c.drawRoundRect(rect, 8f * scale, 8f * scale, paint);
            }
        } else if (fmt == StoryScript.FORMAT_PODCAST) {
            float lX = w * 0.26f, rX = w * 0.74f, py = h * 0.30f;
            boolean leftActive = (idx % 2 == 0);
            paint.reset();
            paint.setAntiAlias(true);
            paint.setColor(leftActive ? Color.parseColor("#22D3EE") : Color.parseColor("#334155"));
            c.drawCircle(lX, py, (leftActive ? (34f + energy * 10f) : 28f) * scale, paint);
            paint.setColor(!leftActive ? Color.parseColor("#EC4899") : Color.parseColor("#334155"));
            c.drawCircle(rX, py, (!leftActive ? (34f + energy * 10f) : 28f) * scale, paint);
            textPaint.reset();
            textPaint.setAntiAlias(true);
            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(17f * scale);
            textPaint.setTextAlign(Paint.Align.CENTER);
            c.drawText("HOST", lX, py + 6f * scale, textPaint);
            c.drawText("GUEST", rX, py + 6f * scale, textPaint);
        } else if (fmt == StoryScript.FORMAT_NEWS) {
            paint.reset();
            paint.setAntiAlias(true);
            paint.setColor(Color.argb(230, 220, 38, 38));
            rect.set(28f * scale, h * 0.19f, 230f * scale, h * 0.19f + 36f * scale);
            c.drawRoundRect(rect, 10f * scale, 10f * scale, paint);
            textPaint.reset();
            textPaint.setAntiAlias(true);
            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(18f * scale);
            textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            textPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText("● LIVE TREND NEWS", 40f * scale, h * 0.19f + 24f * scale, textPaint);
        }
    }

    private void drawKenBurnsBackdrop(Canvas c, int w, int h, Bitmap bmp, float progress, int sceneIdx, VideoStyleCloner.StyleBlueprint bp) {
        c.drawColor(bp != null ? bp.colorBgTop : Color.parseColor("#040814"));
        float bw = bmp.getWidth();
        float bh = bmp.getHeight();
        float baseScale = Math.max(w / bw, h / bh);
        boolean fastCut = bp != null && "fast_cut".equals(bp.motionStyle);
        float punch = fastCut ? (1.14f + 0.16f * (float) Math.pow(progress, 0.6)) : ((sceneIdx % 2 == 0) ? (1.06f + 0.14f * progress) : (1.20f - 0.14f * progress));
        float drawScale = baseScale * punch;
        float dw = bw * drawScale;
        float dh = bh * drawScale;
        float panBias = (sceneIdx % 2 == 0 ? 1f : -1f) * (progress - 0.5f) * 0.45f;
        float left = (w - dw) * 0.5f + panBias * (dw - w);
        float top = (h - dh) * 0.5f;

        c.save();
        cam3d.save();
        float tiltY = (sceneIdx % 2 == 0 ? 1f : -1f) * ((progress - 0.5f) * (fastCut ? 6.0f : 9.5f));
        float tiltX = (float) Math.sin(progress * Math.PI) * 3.5f;
        cam3d.rotateY(tiltY);
        cam3d.rotateX(tiltX);
        cam3d.getMatrix(camMatrix);
        cam3d.restore();
        camMatrix.preTranslate(-w * 0.5f, -h * 0.5f);
        camMatrix.postTranslate(w * 0.5f, h * 0.5f);
        c.concat(camMatrix);

        rect.set(left, top, left + dw, top + dh);
        paint.reset();
        paint.setFilterBitmap(true);
        c.drawBitmap(bmp, null, rect, paint);
        c.restore();

        int acc = bp != null ? bp.colorAccent : Color.rgb(34, 211, 238);
        int bgBot = bp != null ? bp.colorBgBottom : Color.rgb(4, 8, 22);
        paint.setShader(new RadialGradient(w * 0.5f, h * 0.42f, w * 0.65f,
            Color.argb(46, Color.red(acc), Color.green(acc), Color.blue(acc)), Color.TRANSPARENT, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, paint);
        paint.setShader(new LinearGradient(
            0, 0, 0, h,
            new int[]{
                Color.argb(145, Color.red(bgBot), Color.green(bgBot), Color.blue(bgBot)),
                Color.argb(18, 4, 8, 22),
                Color.argb(32, 4, 8, 22),
                Color.argb(196, Color.red(bgBot), Color.green(bgBot), Color.blue(bgBot))
            },
            new float[]{0f, 0.25f, 0.65f, 1f},
            Shader.TileMode.CLAMP
        ));
        c.drawRect(0, 0, w, h, paint);
        paint.setShader(null);
    }

    public Bitmap renderThumbnail(StoryScript script) {
        return renderThumbnail(script, null);
    }

    public Bitmap renderThumbnail(StoryScript script, Bitmap customBackdrop) {
        int w = script.aspectMode == 0 ? 720 : 1280;
        int h = script.aspectMode == 0 ? 1280 : 720;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        drawFrame(c, w, h, script, 2 % Math.max(1, script.scenes.size()), 0.55f, 2.4f, 0.72f, customBackdrop);

        // Add bold center thumbnail banner stamp matching #070B14 / #22D3EE HUD
        float scale = Math.min(w, h) / 720f;
        paint.reset();
        paint.setAntiAlias(true);
        paint.setColor(Color.argb(235, 7, 11, 20));
        float pillW = w * 0.78f;
        float pillH = 74f * scale;
        float left = (w - pillW) * 0.5f;
        float top = h * 0.16f;
        rect.set(left, top, left + pillW, top + pillH);
        c.drawRoundRect(rect, 36f * scale, 36f * scale, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2.6f * scale);
        paint.setColor(Color.parseColor("#22D3EE"));
        c.drawRoundRect(rect, 36f * scale, 36f * scale, paint);
        paint.setStyle(Paint.Style.FILL);

        textPaint.reset();
        textPaint.setAntiAlias(true);
        textPaint.setColor(Color.WHITE);
        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        textPaint.setTextSize(30f * scale);
        textPaint.setTextAlign(Paint.Align.CENTER);
        String fitTitle = TextUtils.ellipsize("★ " + script.title, textPaint, pillW - 36f * scale, TextUtils.TruncateAt.END).toString();
        c.drawText(fitTitle, w * 0.5f, top + pillH * 0.65f, textPaint);
        return bmp;
    }

    private void drawCartoonBackground(Canvas c, int w, int h, float scale, float t, int idx, float p) {
        int[][] skies = {
            {Color.parseColor("#1E3A8A"), Color.parseColor("#38BDF8"), Color.parseColor("#BAE6FD")},
            {Color.parseColor("#312E81"), Color.parseColor("#EC4899"), Color.parseColor("#FDE68A")},
            {Color.parseColor("#0F172A"), Color.parseColor("#6D28D9"), Color.parseColor("#F472B6")},
            {Color.parseColor("#7C2D12"), Color.parseColor("#F97316"), Color.parseColor("#FEF08A")}
        };
        int[] pal = skies[idx % skies.length];
        paint.reset();
        paint.setAntiAlias(true);
        paint.setShader(new LinearGradient(0, 0, 0, h * 0.78f, pal, new float[]{0f, 0.62f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, paint);
        paint.setShader(null);

        // Glowing Sun/Moon
        float sunX = w * (0.78f - 0.08f * idx);
        float sunY = h * 0.22f + (float) Math.sin(t * 0.8f) * 8f * scale;
        paint.setShader(new RadialGradient(sunX, sunY, 150f * scale,
            Color.argb(170, 255, 240, 170), Color.argb(0, 255, 200, 100), Shader.TileMode.CLAMP));
        c.drawCircle(sunX, sunY, 150f * scale, paint);
        paint.setShader(null);
        paint.setColor(Color.parseColor("#FEF9C3"));
        c.drawCircle(sunX, sunY, 54f * scale, paint);

        // Drifting stylized clouds
        paint.setColor(Color.argb(190, 255, 255, 255));
        for (int i = 0; i < 4; i++) {
            float cx = ((w + 260f * scale) - ((t * (38f + i * 14f) * scale + i * 240f * scale) % (w + 340f * scale)));
            float cy = h * (0.17f + (i % 3) * 0.075f);
            drawCloud(c, cx, cy, (0.75f + (i % 2) * 0.35f) * scale);
        }

        // Far hills
        paint.setColor(Color.parseColor("#1E293B"));
        path.reset();
        path.moveTo(0, h * 0.66f);
        for (int x = 0; x <= w + 40; x += 40) {
            float y = h * 0.63f + (float) Math.sin((x * 0.006f) + t * 0.6f) * 32f * scale;
            path.lineTo(x, y);
        }
        path.lineTo(w, h);
        path.lineTo(0, h);
        path.close();
        c.drawPath(path, paint);

        // Mid hills
        paint.setColor(Color.parseColor("#10B981"));
        path.reset();
        path.moveTo(0, h * 0.72f);
        for (int x = 0; x <= w + 40; x += 32) {
            float y = h * 0.70f + (float) Math.cos((x * 0.008f) + t * 1.1f) * 24f * scale;
            path.lineTo(x, y);
        }
        path.lineTo(w, h);
        path.lineTo(0, h);
        path.close();
        c.drawPath(path, paint);

        // Foreground ground
        paint.setColor(Color.parseColor("#065F46"));
        c.drawRect(0, h * 0.76f, w, h, paint);

        // Floating golden fireflies / sparkles
        for (int i = 0; i < 16; i++) {
            float fx = (float) ((Math.sin(i * 1.7f + t * 0.7f) * 0.45f + 0.5f) * w);
            float fy = (float) ((Math.cos(i * 2.3f + t * 0.9f) * 0.25f + 0.45f) * h);
            float r = (3f + (i % 4)) * scale * (0.6f + 0.4f * (float) Math.sin(t * 4f + i));
            paint.setColor(Color.argb(190, 253, 224, 71));
            c.drawCircle(fx, fy, r, paint);
        }
    }

    private void drawCloud(Canvas c, float x, float y, float s) {
        c.drawCircle(x, y, 28f * s, paint);
        c.drawCircle(x + 28f * s, y - 10f * s, 34f * s, paint);
        c.drawCircle(x + 58f * s, y, 26f * s, paint);
        rect.set(x - 26f * s, y - 4f * s, x + 82f * s, y + 26f * s);
        c.drawRoundRect(rect, 15f * s, 15f * s, paint);
    }

    private void drawCyberBackground(Canvas c, int w, int h, float scale, float t, int idx, float energy) {
        paint.reset();
        paint.setAntiAlias(true);
        paint.setShader(new LinearGradient(0, 0, 0, h,
            Color.parseColor("#070417"), Color.parseColor("#1E0938"), Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, paint);
        paint.setShader(null);

        // Retro Synthwave Sun
        float horizonY = h * 0.66f;
        float sunR = (135f + energy * 18f) * scale;
        paint.setShader(new LinearGradient(0, horizonY - sunR * 1.8f, 0, horizonY,
            Color.parseColor("#FDE047"), Color.parseColor("#EC4899"), Shader.TileMode.CLAMP));
        c.drawCircle(w * 0.5f, horizonY - sunR * 0.55f, sunR, paint);
        paint.setShader(null);

        // Scanline cuts across synth sun
        paint.setColor(Color.parseColor("#130626"));
        for (int i = 0; i < 6; i++) {
            float ly = horizonY - (i * 22f * scale);
            c.drawRect(w * 0.5f - sunR - 4, ly, w * 0.5f + sunR + 4, ly + (4f + i * 0.7f) * scale, paint);
        }

        // Perspective neon grid floor
        paint.setColor(Color.argb(150, 34, 211, 238));
        paint.setStrokeWidth(2.2f * scale);
        c.drawLine(0, horizonY, w, horizonY, paint);
        for (int i = -8; i <= 8; i++) {
            float topX = w * 0.5f + i * 32f * scale;
            float botX = w * 0.5f + i * 165f * scale;
            c.drawLine(topX, horizonY, botX, h, paint);
        }
        for (int j = 1; j <= 9; j++) {
            float phase = ((j / 9f) + (t * 0.35f) % (1f / 9f));
            float y = horizonY + (float) Math.pow(phase, 1.8) * (h - horizonY);
            c.drawLine(0, y, w, y, paint);
        }

        // Neon floating particles
        paint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 18; i++) {
            float px = ((i * 97f + t * 40f * (i % 3 + 1)) % w);
            float py = ((i * 63f) % (horizonY * 0.85f));
            paint.setColor((i % 2 == 0) ? Color.argb(180, 6, 182, 212) : Color.argb(180, 236, 72, 153));
            c.drawCircle(px, py, (2.5f + (i % 3)) * scale, paint);
        }
    }

    private void drawCosmicBackground(Canvas c, int w, int h, float scale, float t, int idx, float energy) {
        paint.reset();
        paint.setAntiAlias(true);
        paint.setShader(new LinearGradient(0, 0, w, h,
            Color.parseColor("#030712"), Color.parseColor("#0F172A"), Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, paint);
        paint.setShader(null);

        // Nebula glow clouds
        int neb1 = (idx % 2 == 0) ? Color.argb(95, 124, 58, 237) : Color.argb(95, 6, 182, 212);
        int neb2 = (idx % 2 == 0) ? Color.argb(80, 236, 72, 153) : Color.argb(80, 59, 130, 246);
        paint.setShader(new RadialGradient(w * 0.25f, h * 0.32f, 280f * scale, neb1, Color.TRANSPARENT, Shader.TileMode.CLAMP));
        c.drawCircle(w * 0.25f, h * 0.32f, 280f * scale, paint);
        paint.setShader(new RadialGradient(w * 0.78f, h * 0.56f, 260f * scale, neb2, Color.TRANSPARENT, Shader.TileMode.CLAMP));
        c.drawCircle(w * 0.78f, h * 0.56f, 260f * scale, paint);
        paint.setShader(null);

        // Parallax starfield
        for (int i = 0; i < 48; i++) {
            float speed = (i % 3 + 1) * 18f * scale;
            float sx = ((i * 73f * scale - t * speed) % w + w) % w;
            float sy = (i * 137f * scale) % h;
            float alpha = 110 + (int) (130 * (0.5f + 0.5f * Math.sin(t * 3f + i)));
            paint.setColor(Color.argb(alpha, 248, 250, 252));
            c.drawCircle(sx, sy, (1.5f + (i % 3) * 1.1f) * scale, paint);
        }

        // Ringed Planet in corner
        float px = w * 0.78f;
        float py = h * 0.27f + (float) Math.sin(t * 0.9f) * 10f * scale;
        paint.setShader(new LinearGradient(px - 60 * scale, py - 60 * scale, px + 60 * scale, py + 60 * scale,
            Color.parseColor("#38BDF8"), Color.parseColor("#6366F1"), Shader.TileMode.CLAMP));
        c.drawCircle(px, py, 52f * scale, paint);
        paint.setShader(null);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(7f * scale);
        paint.setColor(Color.argb(170, 244, 114, 182));
        c.save();
        c.rotate(-22f, px, py);
        rect.set(px - 95f * scale, py - 18f * scale, px + 95f * scale, py + 18f * scale);
        c.drawOval(rect, paint);
        c.restore();
        paint.setStyle(Paint.Style.FILL);
    }

    private void drawKineticBackground(Canvas c, int w, int h, float scale, float t, int idx, float energy) {
        int[][] grads = {
            {Color.parseColor("#0F172A"), Color.parseColor("#1E1B4B")},
            {Color.parseColor("#18181B"), Color.parseColor("#3B0764")},
            {Color.parseColor("#042F2E"), Color.parseColor("#0F172A")},
            {Color.parseColor("#1E1B4B"), Color.parseColor("#4C0519")}
        };
        int[] g = grads[idx % grads.length];
        paint.reset();
        paint.setAntiAlias(true);
        paint.setShader(new LinearGradient(0, 0, w, h, g[0], g[1], Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, paint);
        paint.setShader(null);

        // Morphing neon circles
        for (int i = 0; i < 5; i++) {
            float bx = w * (0.2f + 0.16f * i) + (float) Math.sin(t * 0.9f + i) * 30f * scale;
            float by = h * (0.25f + 0.12f * (i % 3)) + (float) Math.cos(t * 1.1f + i) * 35f * scale;
            float br = (90f + (i % 2) * 50f + energy * 35f) * scale;
            paint.setColor(Color.argb(38, 6 + i * 35, 182, 235));
            c.drawCircle(bx, by, br, paint);
        }
    }

    private void drawCartoonHero(Canvas c, float cx, float cy, float s, float t, int mood, float energy, float p) {
        float walkBob = (float) Math.abs(Math.sin(t * 6.5f)) * 12f * s;
        float x = cx + (float) Math.sin(t * 1.6f) * 34f * s;
        float y = cy - walkBob + 30f * s;

        // Ground shadow
        paint.reset();
        paint.setAntiAlias(true);
        paint.setColor(Color.argb(95, 0, 0, 0));
        rect.set(x - 62f * s, cy + 148f * s, x + 62f * s, cy + 170f * s);
        c.drawOval(rect, paint);

        // Animated legs
        float legSwing = (float) Math.sin(t * 6.5f) * 20f * s;
        paint.setColor(Color.parseColor("#1E293B"));
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(18f * s);
        c.drawLine(x - 20f * s, y + 60f * s, x - 24f * s + legSwing, y + 122f * s, paint);
        c.drawLine(x + 20f * s, y + 60f * s, x + 24f * s - legSwing, y + 122f * s, paint);

        // Shoes
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.parseColor("#F97316"));
        c.drawCircle(x - 24f * s + legSwing, y + 124f * s, 13f * s, paint);
        c.drawCircle(x + 24f * s - legSwing, y + 124f * s, 13f * s, paint);

        // Animated arms (waving in outro/excited mood!)
        float armWave = (mood == 2 || mood == 3)
            ? -55f * s + (float) Math.sin(t * 10f) * 26f * s
            : (float) Math.cos(t * 6.5f) * 22f * s;
        paint.setColor(Color.parseColor("#FDBA74"));
        paint.setStrokeWidth(15f * s);
        c.drawLine(x - 42f * s, y + 8f * s, x - 78f * s, y + 48f * s - armWave * 0.4f, paint);
        c.drawLine(x + 42f * s, y + 8f * s, x + 82f * s, y + 25f * s + armWave, paint);

        // Hoodie Torso
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(new LinearGradient(x - 50 * s, y - 10 * s, x + 50 * s, y + 70 * s,
            Color.parseColor("#7C3AED"), Color.parseColor("#06B6D4"), Shader.TileMode.CLAMP));
        rect.set(x - 46f * s, y - 10f * s, x + 46f * s, y + 72f * s);
        c.drawRoundRect(rect, 28f * s, 28f * s, paint);
        paint.setShader(null);

        // Cute star emblem on shirt
        paint.setColor(Color.parseColor("#FDE047"));
        c.drawCircle(x, y + 30f * s, 10f * s, paint);

        // Head
        float headY = y - 62f * s;
        paint.setColor(Color.parseColor("#FED7AA"));
        c.drawCircle(x, headY, 54f * s, paint);

        // Stylized Hair
        paint.setColor(Color.parseColor("#1E1B4B"));
        rect.set(x - 56f * s, headY - 62f * s, x + 56f * s, headY + 4f * s);
        c.drawArc(rect, 180f, 180f, true, paint);
        c.drawCircle(x - 24f * s, headY - 46f * s, 20f * s, paint);
        c.drawCircle(x + 12f * s, headY - 52f * s, 24f * s, paint);

        // Blinking Eyes
        boolean blink = ((int) (t * 2.2f)) % 7 == 0 && (t % 1f) < 0.14f;
        paint.setColor(Color.parseColor("#0F172A"));
        if (blink) {
            paint.setStrokeWidth(4.5f * s);
            c.drawLine(x - 25f * s, headY - 6f * s, x - 9f * s, headY - 6f * s, paint);
            c.drawLine(x + 9f * s, headY - 6f * s, x + 25f * s, headY - 6f * s, paint);
        } else {
            c.drawCircle(x - 17f * s, headY - 7f * s, 7.5f * s, paint);
            c.drawCircle(x + 17f * s, headY - 7f * s, 7.5f * s, paint);
            paint.setColor(Color.WHITE);
            c.drawCircle(x - 19f * s, headY - 9f * s, 2.7f * s, paint);
            c.drawCircle(x + 15f * s, headY - 9f * s, 2.7f * s, paint);
        }

        // Cheeks
        paint.setColor(Color.argb(120, 244, 114, 182));
        c.drawCircle(x - 30f * s, headY + 9f * s, 8f * s, paint);
        c.drawCircle(x + 30f * s, headY + 9f * s, 8f * s, paint);

        // Lip-sync Mouth driven by real audio energy!
        float mouthOpen = (4f + energy * 18f) * s;
        paint.setColor(Color.parseColor("#991B1B"));
        rect.set(x - 14f * s, headY + 14f * s, x + 14f * s, headY + 14f * s + mouthOpen);
        c.drawRoundRect(rect, 8f * s, 8f * s, paint);
    }

    private void drawCyberAvatar(Canvas c, float cx, float cy, float s, float t, int mood, float energy) {
        float y = cy + (float) Math.sin(t * 2.8f) * 14f * s;
        // Outer reactive neon halo
        paint.reset();
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth((4f + energy * 5f) * s);
        paint.setColor(Color.argb(200, 34, 211, 238));
        c.drawCircle(cx, y, (118f + energy * 24f) * s, paint);

        paint.setColor(Color.argb(160, 236, 72, 153));
        c.save();
        c.rotate(t * 45f, cx, y);
        rect.set(cx - 138f * s, y - 138f * s, cx + 138f * s, y + 138f * s);
        c.drawArc(rect, 0, 110, false, paint);
        c.drawArc(rect, 180, 110, false, paint);
        c.restore();

        // Stylish futuristic visor character bust
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(new LinearGradient(cx - 70 * s, y - 90 * s, cx + 70 * s, y + 90 * s,
            Color.parseColor("#312E81"), Color.parseColor("#0F172A"), Shader.TileMode.CLAMP));
        c.drawCircle(cx, y, 88f * s, paint);
        paint.setShader(null);

        // Neon visor
        paint.setShader(new LinearGradient(cx - 60 * s, y, cx + 60 * s, y,
            Color.parseColor("#22D3EE"), Color.parseColor("#EC4899"), Shader.TileMode.CLAMP));
        rect.set(cx - 58f * s, y - 24f * s, cx + 58f * s, y + 12f * s);
        c.drawRoundRect(rect, 16f * s, 16f * s, paint);
        paint.setShader(null);

        // Voice waveform mouth inside avatar
        paint.setColor(Color.parseColor("#38BDF8"));
        for (int i = -4; i <= 4; i++) {
            float barH = (6f + energy * 28f * (1f - Math.abs(i) * 0.16f) * (float) Math.abs(Math.sin(t * 12f + i))) * s;
            float bx = cx + i * 10f * s;
            rect.set(bx - 3f * s, y + 40f * s - barH * 0.5f, bx + 3f * s, y + 40f * s + barH * 0.5f);
            c.drawRoundRect(rect, 3f * s, 3f * s, paint);
        }
    }

    private void drawRocketAndAstronaut(Canvas c, float cx, float cy, float s, float t, int mood, float energy) {
        float rx = cx + (float) Math.sin(t * 1.8f) * 26f * s;
        float ry = cy + (float) Math.cos(t * 2.5f) * 16f * s;

        c.save();
        c.rotate((float) Math.sin(t * 1.4f) * 7f, rx, ry);

        // Thruster flame
        paint.reset();
        paint.setAntiAlias(true);
        float flameLen = (58f + energy * 38f + (float) Math.sin(t * 25f) * 14f) * s;
        paint.setShader(new LinearGradient(rx, ry + 75 * s, rx, ry + 75 * s + flameLen,
            Color.parseColor("#FEF08A"), Color.parseColor("#EF4444"), Shader.TileMode.CLAMP));
        path.reset();
        path.moveTo(rx - 22f * s, ry + 75f * s);
        path.lineTo(rx, ry + 75f * s + flameLen);
        path.lineTo(rx + 22f * s, ry + 75f * s);
        path.close();
        c.drawPath(path, paint);
        paint.setShader(null);

        // Fins
        paint.setColor(Color.parseColor("#EC4899"));
        path.reset();
        path.moveTo(rx - 44f * s, ry + 26f * s);
        path.lineTo(rx - 78f * s, ry + 86f * s);
        path.lineTo(rx - 30f * s, ry + 68f * s);
        path.close();
        c.drawPath(path, paint);

        path.reset();
        path.moveTo(rx + 44f * s, ry + 26f * s);
        path.lineTo(rx + 78f * s, ry + 86f * s);
        path.lineTo(rx + 30f * s, ry + 68f * s);
        path.close();
        c.drawPath(path, paint);

        // Rocket Body
        paint.setShader(new LinearGradient(rx - 46 * s, ry - 110 * s, rx + 46 * s, ry + 80 * s,
            Color.parseColor("#F8FAFC"), Color.parseColor("#94A3B8"), Shader.TileMode.CLAMP));
        rect.set(rx - 46f * s, ry - 90f * s, rx + 46f * s, ry + 78f * s);
        c.drawRoundRect(rect, 46f * s, 90f * s, paint);
        paint.setShader(null);

        // Nose Cone
        paint.setColor(Color.parseColor("#06B6D4"));
        path.reset();
        path.moveTo(rx - 32f * s, ry - 66f * s);
        path.lineTo(rx, ry - 135f * s);
        path.lineTo(rx + 32f * s, ry - 66f * s);
        path.close();
        c.drawPath(path, paint);

        // Porthole Window
        paint.setColor(Color.parseColor("#0EA5E9"));
        c.drawCircle(rx, ry - 10f * s, 26f * s, paint);
        paint.setColor(Color.parseColor("#E0F2FE"));
        c.drawCircle(rx - 7f * s, ry - 17f * s, 8f * s, paint);
        c.restore();
    }

    private void drawKineticEmblem(Canvas c, float cx, float cy, float s, float t, int mood, float energy) {
        paint.reset();
        paint.setAntiAlias(true);
        for (int i = 3; i >= 1; i--) {
            float r = (55f * i + energy * 24f) * s;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(4f * s);
            paint.setColor(Color.argb(200 - i * 40, 34, 211, 238));
            c.save();
            c.rotate(t * (i % 2 == 0 ? 35f : -28f), cx, cy);
            rect.set(cx - r, cy - r, cx + r, cy + r);
            c.drawRoundRect(rect, 34f * s, 34f * s, paint);
            c.restore();
        }
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(new LinearGradient(cx - 48 * s, cy - 48 * s, cx + 48 * s, cy + 48 * s,
            Color.parseColor("#F97316"), Color.parseColor("#EC4899"), Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, (46f + energy * 14f) * s, paint);
        paint.setShader(null);

        paint.setColor(Color.WHITE);
        path.reset();
        path.moveTo(cx - 14f * s, cy - 22f * s);
        path.lineTo(cx + 24f * s, cy);
        path.lineTo(cx - 14f * s, cy + 22f * s);
        path.close();
        c.drawPath(path, paint);
    }

    private void drawEqualizerBars(Canvas c, int w, int h, float s, float t, float energy, int theme) {
        int count = 20;
        float totalW = w * 0.68f;
        float startX = (w - totalW) * 0.5f;
        float barStep = totalW / count;
        float baseY = h * 0.72f;

        paint.reset();
        paint.setAntiAlias(true);
        for (int i = 0; i < count; i++) {
            float wave = (float) Math.abs(Math.sin(t * 7f + i * 0.55f));
            float barH = (10f + (energy * 48f + 12f) * wave) * s;
            paint.setColor(i % 2 == 0 ? Color.argb(210, 6, 182, 212) : Color.argb(210, 236, 72, 153));
            float x = startX + i * barStep;
            rect.set(x, baseY - barH, x + barStep * 0.58f, baseY);
            c.drawRoundRect(rect, 4f * s, 4f * s, paint);
        }
    }

    private void drawTopOverlay(Canvas c, int w, int h, float s, String title, String badge, float p, int idx, int total) {
        drawTopOverlay(c, w, h, s, title, badge, p, idx, total, Color.parseColor("#22D3EE"));
    }

    private void drawTopOverlay(Canvas c, int w, int h, float s, String title, String badge, float p, int idx, int total, int accentCol) {
        float padX = 24f * s;
        float topY = 26f * s;
        float pillH = 42f * s;
        String cleanBadge = (badge == null || badge.trim().isEmpty())
                ? (idx == 0 ? "INTRO" : String.format(Locale.US, "STEP %02d", idx + 1))
                : badge.trim().toUpperCase(Locale.US);
        String leftLabel = "JARVIS OS // " + (cleanBadge.length() > 14 ? cleanBadge.substring(0, 14) : cleanBadge);

        textPaint.reset();
        textPaint.setAntiAlias(true);
        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        textPaint.setTextSize(15f * s);
        textPaint.setTextAlign(Paint.Align.LEFT);
        float leftW = Math.min(w * 0.56f, textPaint.measureText(leftLabel) + 46f * s);

        paint.reset();
        paint.setAntiAlias(true);
        paint.setColor(Color.argb(215, 8, 14, 28));
        rect.set(padX, topY, padX + leftW, topY + pillH);
        c.drawRoundRect(rect, 999f, 999f, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.4f * s);
        paint.setColor(Color.argb(120, Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)));
        c.drawRoundRect(rect, 999f, 999f, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(accentCol);
        c.drawCircle(padX + 18f * s, topY + pillH * 0.5f, 4.5f * s, paint);
        textPaint.setColor(Color.parseColor("#E2E8F0"));
        String fitLeft = TextUtils.ellipsize(leftLabel, textPaint, leftW - 38f * s, TextUtils.TruncateAt.END).toString();
        c.drawText(fitLeft, padX + 30f * s, topY + pillH * 0.64f, textPaint);

        String rightLabel = String.format(Locale.US, "%02d / %02d", idx + 1, Math.max(1, total));
        float rightW = textPaint.measureText(rightLabel) + 34f * s;
        RectF rPill = new RectF(w - padX - rightW, topY, w - padX, topY + pillH);
        paint.setColor(Color.argb(215, 15, 23, 42));
        c.drawRoundRect(rPill, 999f, 999f, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.2f * s);
        paint.setColor(Color.argb(85, 148, 163, 184));
        c.drawRoundRect(rPill, 999f, 999f, paint);
        paint.setStyle(Paint.Style.FILL);
        textPaint.setColor(accentCol);
        textPaint.setTextAlign(Paint.Align.CENTER);
        c.drawText(rightLabel, rPill.centerX(), rPill.centerY() + 5f * s, textPaint);
    }

    private void drawStyledCaption(Canvas c, int w, int h, float s, String subtitle, float p, String mode, int accentCol) {
        if (subtitle == null || subtitle.trim().isEmpty()) return;
        if ("center_pop".equals(mode)) {
            float pop = p < 0.14f ? (0.78f + (p / 0.14f) * 0.28f) : 1.0f;
            prepLayoutPaint(Color.WHITE, 36f * s * pop, Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            layoutPaint.setShadowLayer(12f * s, 0f, 4f * s, Color.BLACK);
            float boxW = w * 0.86f;
            StaticLayout layout = StaticLayout.Builder
                .obtain(subtitle.toUpperCase(java.util.Locale.US), 0, subtitle.length(), layoutPaint, (int) boxW)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(6f * s, 1.0f)
                .build();
            float cy = h * 0.80f - layout.getHeight() * 0.5f;
            c.save();
            c.translate((w - boxW) * 0.5f, cy);
            layout.draw(c);
            c.restore();
            return;
        }
        if ("top_hook".equals(mode) || "minimal".equals(mode)) {
            float boxW = w * 0.84f;
            float left = (w - boxW) * 0.5f;
            prepLayoutPaint(Color.WHITE, ("top_hook".equals(mode) ? 31f : 27f) * s, Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            layoutPaint.setShadowLayer(8f * s, 0f, 3f * s, Color.BLACK);
            StaticLayout layout = StaticLayout.Builder
                .obtain(subtitle, 0, subtitle.length(), layoutPaint, (int) (boxW - 32f * s))
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(5f * s, 1.0f)
                .build();
            float top = "top_hook".equals(mode) ? (h * 0.14f) : (h - layout.getHeight() - 64f * s);
            if ("top_hook".equals(mode)) {
                paint.reset();
                paint.setAntiAlias(true);
                paint.setColor(Color.argb(215, 10, 14, 24));
                rect.set(left, top - 16f * s, left + boxW, top + layout.getHeight() + 18f * s);
                c.drawRoundRect(rect, 20f * s, 20f * s, paint);
            }
            c.save();
            c.translate(left + 16f * s, top);
            layout.draw(c);
            c.restore();
            return;
        }
        drawSubtitleCard(c, w, h, s, subtitle, p, accentCol);
    }

    private void drawSubtitleCard(Canvas c, int w, int h, float s, String subtitle, float p) {
        drawSubtitleCard(c, w, h, s, subtitle, p, Color.parseColor("#22D3EE"));
    }

    private void drawSubtitleCard(Canvas c, int w, int h, float s, String subtitle, float p, int accentCol) {
        if (subtitle == null || subtitle.trim().isEmpty()) return;

        float boxW = w * 0.86f;
        float left = (w - boxW) * 0.5f;
        float cardBottom = h - 42f * s;

        prepLayoutPaint(Color.WHITE, 30f * s, Typeface.create(Typeface.DEFAULT, Typeface.BOLD));

        StaticLayout layout = StaticLayout.Builder
            .obtain(subtitle, 0, subtitle.length(), layoutPaint, (int) (boxW - 44f * s))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(6f * s, 1.0f)
            .build();

        float boxH = layout.getHeight() + 36f * s;
        float top = cardBottom - boxH;

        paint.reset();
        paint.setAntiAlias(true);
        paint.setColor(Color.argb(205, 11, 15, 28));
        rect.set(left, top, left + boxW, cardBottom);
        c.drawRoundRect(rect, 24f * s, 24f * s, paint);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2.2f * s);
        paint.setColor(Color.argb(195, Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)));
        c.drawRoundRect(rect, 24f * s, 24f * s, paint);
        paint.setStyle(Paint.Style.FILL);

        c.save();
        c.translate(left + 22f * s, top + 18f * s);
        layout.draw(c);
        c.restore();
    }

    // ==================== TRUE 3D PROJECTION & PRO CINEMA ENGINES ====================

    private void draw3DPolyBackground(Canvas c, int w, int h, float scale, float t, int idx, float energy) {
        paint.reset();
        paint.setAntiAlias(true);
        paint.setShader(new LinearGradient(0, 0, 0, h,
            Color.parseColor("#070B14"), Color.parseColor("#0B1224"), Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, paint);
        paint.setShader(null);

        // Ambient cyber-indigo radial glow centered behind stage
        paint.setShader(new RadialGradient(w * 0.5f, h * 0.44f, (330f + energy * 70f) * scale,
            Color.argb(62, 34, 211, 238), Color.TRANSPARENT, Shader.TileMode.CLAMP));
        c.drawCircle(w * 0.5f, h * 0.44f, (330f + energy * 70f) * scale, paint);
        paint.setShader(null);

        // Subtle crisp blueprint grid (no harsh purple floor perspective rays)
        paint.setColor(Color.argb(16, 148, 163, 184));
        paint.setStrokeWidth(1.2f * scale);
        float step = 52f * scale;
        float yOff = (-t * 14f * scale) % step;
        for (float gx = 0f; gx < w; gx += step) {
            c.drawLine(gx, 0, gx, h, paint);
        }
        for (float gy = yOff; gy < h; gy += step) {
            c.drawLine(0, gy, w, gy, paint);
        }

        // Cosmic twinkling starfield dots
        for (int i = 0; i < 28; i++) {
            float px = (float) ((Math.sin(i * 1.93 + t * 0.14) * 0.46 + 0.5) * w);
            float py = ((i * 89f * scale + t * 22f * scale) % h);
            float tw = 0.45f + 0.55f * (float) Math.sin(t * 2.4 + i);
            float rad = (1.3f + (i % 3) * 0.9f) * scale;
            paint.setColor(Color.argb((int) (135 * tw), i % 3 == 0 ? 34 : 226, i % 3 == 0 ? 211 : 232, i % 3 == 0 ? 238 : 240));
            c.drawCircle(px, py, rad, paint);
        }
    }

    private void draw3DPolyCrystal(Canvas c, float cx, float cy, float s, float t, int mood, float energy) {
        // 3D Octahedron shaded with directional lighting + painter's depth sort
        float r = (125f + energy * 22f) * s;
        double ax = t * 0.9;
        double ay = t * 1.35 + mood * 0.5;
        double az = Math.sin(t * 0.7) * 0.35;

        double[][] verts = {
            {0, -1.25, 0}, {1, 0, 0}, {0, 0, 1}, {-1, 0, 0}, {0, 0, -1}, {0, 1.25, 0}
        };
        float[][] proj = new float[verts.length][3]; // x, y, z
        for (int i = 0; i < verts.length; i++) {
            double x = verts[i][0], y = verts[i][1], z = verts[i][2];
            // Rotate X
            double y1 = y * Math.cos(ax) - z * Math.sin(ax);
            double z1 = y * Math.sin(ax) + z * Math.cos(ax);
            // Rotate Y
            double x2 = x * Math.cos(ay) + z1 * Math.sin(ay);
            double z2 = -x * Math.sin(ay) + z1 * Math.cos(ay);
            // Rotate Z
            double x3 = x2 * Math.cos(az) - y1 * Math.sin(az);
            double y3 = x2 * Math.sin(az) + y1 * Math.cos(az);

            double dist = 3.4;
            double f = dist / (dist - z2);
            proj[i][0] = cx + (float) (x3 * r * f);
            proj[i][1] = cy + (float) (y3 * r * f);
            proj[i][2] = (float) z2;
        }

        int[][] faces = {
            {0, 1, 2}, {0, 2, 3}, {0, 3, 4}, {0, 4, 1},
            {5, 2, 1}, {5, 3, 2}, {5, 4, 3}, {5, 1, 4}
        };
        float[] faceDepth = new float[faces.length];
        Integer[] order = {0, 1, 2, 3, 4, 5, 6, 7};
        for (int i = 0; i < faces.length; i++) {
            faceDepth[i] = (proj[faces[i][0]][2] + proj[faces[i][1]][2] + proj[faces[i][2]][2]) / 3f;
        }
        java.util.Arrays.sort(order, (a, b) -> Float.compare(faceDepth[a], faceDepth[b]));

        paint.reset();
        paint.setAntiAlias(true);
        for (int fIdx : order) {
            int[] f = faces[fIdx];
            float shade = Math.max(0.25f, Math.min(1f, (faceDepth[fIdx] + 1.0f) * 0.55f));
            int red = (int) ((fIdx % 2 == 0 ? 34 : 236) * shade);
            int grn = (int) ((fIdx % 2 == 0 ? 211 : 72) * shade);
            int blu = (int) ((fIdx % 2 == 0 ? 238 : 185) * shade);

            path.reset();
            path.moveTo(proj[f[0]][0], proj[f[0]][1]);
            path.lineTo(proj[f[1]][0], proj[f[1]][1]);
            path.lineTo(proj[f[2]][0], proj[f[2]][1]);
            path.close();

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(215, red, grn, blu));
            c.drawPath(path, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2.6f * s);
            paint.setColor(Color.argb(230, 248, 250, 252));
            c.drawPath(path, paint);
        }

        // Orbiting 3D tilt rings
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth((3.5f + energy * 3f) * s);
        for (int k = 0; k < 2; k++) {
            c.save();
            c.rotate((k == 0 ? 28f : -32f) + (float) Math.sin(t) * 14f, cx, cy);
            paint.setColor(k == 0 ? Color.argb(190, 34, 211, 238) : Color.argb(180, 244, 114, 182));
            rect.set(cx - 178f * s, cy - 52f * s, cx + 178f * s, cy + 52f * s);
            c.drawOval(rect, paint);
            c.restore();
        }
        paint.setStyle(Paint.Style.FILL);
    }

    private void draw3DDepthParticles(Canvas c, int w, int h, float scale, float t, float energy, int theme) {
        paint.reset();
        paint.setAntiAlias(true);
        float vpX = w * 0.5f + (float) Math.sin(t * 0.7) * 28f * scale;
        float vpY = h * 0.45f + (float) Math.cos(t * 0.5) * 18f * scale;
        for (int i = 0; i < 14; i++) {
            float z = 0.6f + (((i * 0.41f) - (t * 0.55f)) % 3.2f + 3.2f) % 3.2f;
            float angle = i * 1.37f + t * 0.35f;
            float px = vpX + (float) Math.cos(angle) * (250f * scale) / z;
            float py = vpY + (float) Math.sin(angle * 0.9f) * (220f * scale) / z;
            float rad = Math.max(1.8f, (9f / z) * scale * (1f + energy * 0.35f));
            paint.setColor(i % 2 == 0 ? Color.argb(125, 34, 211, 238) : Color.argb(115, 244, 114, 182));
            c.drawCircle(px, py, rad, paint);
        }
    }

    private void draw3DCityBackground(Canvas c, int w, int h, float scale, float t, int idx, float energy) {
        paint.reset();
        paint.setAntiAlias(true);
        paint.setShader(new LinearGradient(0, 0, 0, h,
            Color.parseColor("#020617"), Color.parseColor("#2E1065"), Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, paint);
        paint.setShader(null);

        float vpX = w * 0.5f + (float) Math.sin(t * 0.65) * 26f * scale;
        float vpY = h * 0.44f;

        // Volumetric sunset / core glow
        paint.setShader(new RadialGradient(vpX, vpY, (240f + energy * 45f) * scale,
            Color.argb(195, 249, 115, 22), Color.TRANSPARENT, Shader.TileMode.CLAMP));
        c.drawCircle(vpX, vpY, (240f + energy * 45f) * scale, paint);
        paint.setShader(null);

        // 3D Neon Road Perspective Grid on Lower Half
        paint.setColor(Color.argb(85, 34, 211, 238));
        paint.setStrokeWidth(1.8f * scale);
        for (int r = -4; r <= 4; r++) {
            c.drawLine(vpX + r * 24f * scale, vpY + 55f * scale, vpX + r * 175f * scale, h, paint);
        }

        // True Extruded 3D Skyscrapers (Front + Side 3D Face + Lit Windows)
        for (int layer = 6; layer >= 1; layer--) {
            float z = ((layer - (t * 1.35f) % 1f));
            if (z < 0.38f) z += 6f;
            float persp = 1.65f / z;
            float bW = 78f * scale * persp;
            float depthW = 28f * scale * persp;
            float bH = (185f + (layer % 3) * 62f) * scale * persp;
            float laneOff = 192f * scale * persp;
            float baseY = vpY + 135f * scale * persp;

            for (int side = -1; side <= 1; side += 2) {
                float bx = vpX + side * laneOff - bW * 0.5f;
                float topY = baseY - bH;

                // Front 3D shaded wall
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.rgb((int) Math.min(55, 12 + 22 * persp), 20, (int) Math.min(115, 42 + 40 * persp)));
                c.drawRect(bx, topY, bx + bW, baseY, paint);

                // Inner 3D side extrusion toward vanishing center
                path.reset();
                if (side < 0) {
                    path.moveTo(bx + bW, topY);
                    path.lineTo(bx + bW + depthW, topY + 14f * scale * persp);
                    path.lineTo(bx + bW + depthW, baseY - 12f * scale * persp);
                    path.lineTo(bx + bW, baseY);
                } else {
                    path.moveTo(bx, topY);
                    path.lineTo(bx - depthW, topY + 14f * scale * persp);
                    path.lineTo(bx - depthW, baseY - 12f * scale * persp);
                    path.lineTo(bx, baseY);
                }
                path.close();
                paint.setColor(Color.rgb((int) Math.min(35, 8 + 14 * persp), 12, (int) Math.min(80, 26 + 26 * persp)));
                c.drawPath(path, paint);

                // Animated neon windows on front face
                int winColor = side < 0 ? Color.argb(180, 34, 211, 238) : Color.argb(180, 236, 72, 153);
                paint.setColor(winColor);
                float wyStep = 22f * scale * persp;
                for (float wy = topY + 12f * scale * persp; wy < baseY - 16f * scale * persp; wy += wyStep) {
                    c.drawRect(bx + 10f * scale * persp, wy, bx + bW * 0.42f, wy + 7f * scale * persp, paint);
                    c.drawRect(bx + bW * 0.56f, wy, bx + bW - 10f * scale * persp, wy + 7f * scale * persp, paint);
                }

                // Glowing roof edge
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2.2f * scale);
                paint.setColor(side < 0 ? Color.argb(210, 34, 211, 238) : Color.argb(210, 244, 114, 182));
                c.drawRect(bx, topY, bx + bW, baseY, paint);
                paint.setStyle(Paint.Style.FILL);
            }
        }
    }

    private void draw3DCineEmblem(Canvas c, float cx, float cy, float s, float t, int mood, float energy) {
        // Solid Z-sorted 3D Shaded Cube + Orbiting 3D Gyro Rings
        float r = (88f + energy * 18f) * s;
        double ax = t * 0.85;
        double ay = t * 1.25 + mood * 0.35;
        double[][] cube = {
            {-1, -1, -1}, {1, -1, -1}, {1, 1, -1}, {-1, 1, -1},
            {-1, -1, 1}, {1, -1, 1}, {1, 1, 1}, {-1, 1, 1}
        };
        float[][] p = new float[8][3];
        for (int i = 0; i < 8; i++) {
            double x = cube[i][0], y = cube[i][1], z = cube[i][2];
            double y1 = y * Math.cos(ax) - z * Math.sin(ax);
            double z1 = y * Math.sin(ax) + z * Math.cos(ax);
            double x2 = x * Math.cos(ay) + z1 * Math.sin(ay);
            double z2 = -x * Math.sin(ay) + z1 * Math.cos(ay);
            double f = 3.4 / (3.4 - z2);
            p[i][0] = cx + (float) (x2 * r * f);
            p[i][1] = cy + (float) (y1 * r * f);
            p[i][2] = (float) z2;
        }
        int[][] quads = {
            {0,1,2,3}, {4,5,6,7}, {0,1,5,4}, {2,3,7,6}, {0,3,7,4}, {1,2,6,5}
        };
        float[] zAvg = new float[6];
        Integer[] order = {0,1,2,3,4,5};
        for (int i = 0; i < 6; i++) {
            zAvg[i] = (p[quads[i][0]][2] + p[quads[i][1]][2] + p[quads[i][2]][2] + p[quads[i][3]][2]) / 4f;
        }
        java.util.Arrays.sort(order, (a, b) -> Float.compare(zAvg[a], zAvg[b]));

        paint.reset();
        paint.setAntiAlias(true);
        paint.setShader(new RadialGradient(cx, cy, (140f + energy * 30f) * s,
                Color.argb(115, 236, 72, 153), Color.TRANSPARENT, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, (140f + energy * 30f) * s, paint);
        paint.setShader(null);

        for (int qIdx : order) {
            int[] q = quads[qIdx];
            float shade = Math.max(0.35f, Math.min(1f, (zAvg[qIdx] + 1f) * 0.55f));
            path.reset();
            path.moveTo(p[q[0]][0], p[q[0]][1]);
            path.lineTo(p[q[1]][0], p[q[1]][1]);
            path.lineTo(p[q[2]][0], p[q[2]][1]);
            path.lineTo(p[q[3]][0], p[q[3]][1]);
            path.close();

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(qIdx % 2 == 0
                    ? Color.argb(205, (int) (34 * shade), (int) (211 * shade), (int) (238 * shade))
                    : Color.argb(205, (int) (217 * shade), (int) (70 * shade), (int) (239 * shade)));
            c.drawPath(path, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3f * s);
            paint.setColor(Color.argb(235, 255, 255, 255));
            c.drawPath(path, paint);
        }

        // Orbiting 3D Ring Halo
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth((3.5f + energy * 2.5f) * s);
        c.save();
        c.rotate((float) Math.sin(t * 0.9) * 26f + 22f, cx, cy);
        paint.setColor(Color.argb(200, 253, 224, 71));
        rect.set(cx - 175f * s, cy - 48f * s, cx + 175f * s, cy + 48f * s);
        c.drawOval(rect, paint);
        c.restore();
        paint.setStyle(Paint.Style.FILL);
    }

    private void drawCinemaVignette(Canvas c, int w, int h) {
        paint.reset();
        paint.setAntiAlias(true);
        paint.setShader(new RadialGradient(
                w * 0.5f, h * 0.48f, Math.max(w, h) * 0.68f,
                new int[]{Color.TRANSPARENT, Color.argb(42, 3, 6, 14), Color.argb(145, 2, 4, 10)},
                new float[]{0.35f, 0.72f, 1.0f},
                Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, paint);
        paint.setShader(null);
    }

    private void drawTopProgressHairline(Canvas c, int w, float s, float p, int idx, int total, int accentCol) {
        paint.reset();
        paint.setAntiAlias(true);
        paint.setColor(Color.argb(95, 255, 255, 255));
        c.drawRect(0, 0, w, 4f * s, paint);
        paint.setColor(accentCol);
        float overall = (idx + p) / Math.max(1f, (float) total);
        c.drawRect(0, 0, w * Math.max(0.02f, Math.min(1f, overall)), 5f * s, paint);
    }

    private static float easeOutCubic(float t) {
        float x = Math.max(0f, Math.min(1f, t));
        return 1f - (1f - x) * (1f - x) * (1f - x);
    }

    private static String resolveShotcraftRecipe(StoryScript script, StoryScript.Scene sc, int idx, int total) {
        if (sc.recipe != null && !sc.recipe.trim().isEmpty()) {
            return sc.recipe.trim().toLowerCase(Locale.US);
        }
        String txt = ((sc.subtitle != null ? sc.subtitle : "") + " " + (sc.narration != null ? sc.narration : "")).toLowerCase(Locale.US);
        if (idx == 0) return "phone_hud_orb";
        if (idx == total - 1 && total >= 3) return "finale_group";
        if (txt.contains("api") || txt.contains("failover") || txt.contains("limit") || txt.contains("switch") || txt.contains("route")) {
            return (idx % 2 == 1) ? "split_compare" : "node_network";
        }
        if (txt.matches(".*\\b[0-9]{1,5}(?:\\.[0-9]+)?\\s*(?:%|x|k|m|cr|rs|\\$|₹|\\+)?\\b.*") || script.contentFormat == StoryScript.FORMAT_NEWS) {
            return (idx % 2 == 0) ? "dot_matrix_100" : "metric_counter";
        }
        if (txt.contains("code") || txt.contains("terminal") || txt.contains("python") || txt.contains("shell") || txt.contains("jarvis") || script.contentFormat == StoryScript.FORMAT_TECH) {
            return (idx % 3 == 1) ? "terminal_code" : ((idx % 3 == 2) ? "bento_stagger" : "node_network");
        }
        String[] cycle = {"node_network", "bento_stagger", "terminal_code", "split_compare", "dot_matrix_100", "metric_counter"};
        return cycle[idx % cycle.length];
    }

    private void drawShotcraftHero(
        Canvas c, int w, int h, float cx, float cy, float s, float t, float p,
        StoryScript script, int idx, int total, int accentCol, float energy
    ) {
        StoryScript.Scene scene = script.scenes.get(idx);
        String recipe = resolveShotcraftRecipe(script, scene, idx, total);
        float enter = easeOutCubic(p / 0.34f);

        // Faint giant background watermark word matching jarvis_os_reel.mp4 depth
        String rawSub = (scene.subtitle != null && !scene.subtitle.trim().isEmpty()) ? scene.subtitle.trim() : script.title;
        String bgW = rawSub == null ? "JARVIS" : rawSub.trim().split("\\s+")[0].replaceAll("[^a-zA-Z0-9]", "");
        if (bgW.isEmpty()) bgW = "JARVIS";
        if (bgW.length() > 9) bgW = bgW.substring(0, 9);
        textPaint.reset();
        textPaint.setAntiAlias(true);
        textPaint.setColor(Color.argb(11, 255, 255, 255));
        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        textPaint.setTextSize(156f * s);
        textPaint.setTextAlign(Paint.Align.CENTER);
        c.drawText(bgW.toUpperCase(Locale.US), cx, cy + 36f * s, textPaint);

        if ("phone_hud_orb".equals(recipe)) {
            float heroCy = cy - 36f * s;
            float sc = 0.90f + 0.10f * enter;
            c.save();
            c.scale(sc, sc, cx, heroCy);
            // Sweeping dual dashed radar orbital rings
            paint.reset();
            paint.setAntiAlias(true);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2.6f * s);
            paint.setPathEffect(new android.graphics.DashPathEffect(new float[]{16f * s, 12f * s}, t * 48f));
            paint.setColor(Color.argb(165, Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)));
            c.drawCircle(cx, heroCy, 132f * s, paint);
            paint.setPathEffect(new android.graphics.DashPathEffect(new float[]{10f * s, 10f * s}, -t * 36f));
            paint.setColor(Color.argb(190, 99, 102, 241));
            c.drawCircle(cx, heroCy, 94f * s, paint);
            paint.setPathEffect(null);

            // Center rounded-square glowing core emblem
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new RadialGradient(cx, heroCy, 96f * s,
                    Color.argb(95, Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)),
                    Color.TRANSPARENT, Shader.TileMode.CLAMP));
            c.drawCircle(cx, heroCy, 96f * s, paint);
            paint.setShader(null);
            rect.set(cx - 44f * s, heroCy - 44f * s, cx + 44f * s, heroCy + 44f * s);
            paint.setColor(Color.parseColor("#070B14"));
            c.drawRoundRect(rect, 18f * s, 18f * s, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3.2f * s);
            paint.setColor(accentCol);
            c.drawRoundRect(rect, 18f * s, 18f * s, paint);
            paint.setStyle(Paint.Style.FILL);
            c.drawCircle(cx, heroCy, (15f + energy * 5f) * s, paint);
            c.restore();

            // Hero headline below radar rings (zero clipped box!)
            String head = (scene.subtitle != null && !scene.subtitle.trim().isEmpty()) ? scene.subtitle.trim() : script.title;
            prepLayoutPaint(Color.WHITE, 42f * s, Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            layoutPaint.setShadowLayer(14f * s, 0f, 5f * s, Color.BLACK);
            float boxW = w * 0.84f;
            StaticLayout sl = StaticLayout.Builder
                    .obtain(head, 0, Math.min(head.length(), 68), layoutPaint, (int) boxW)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(6f * s, 1.0f)
                    .build();
            c.save();
            c.translate((w - boxW) * 0.5f, heroCy + 148f * s);
            sl.draw(c);
            c.restore();
            return;
        }

        if ("node_network".equals(recipe)) {
            float prog = Math.min(1f, easeOutCubic(p * 1.5f));
            float netCy = cy - 28f * s;
            float orbitR = 148f * s * prog;
            paint.reset();
            paint.setAntiAlias(true);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2f * s);
            paint.setPathEffect(new android.graphics.DashPathEffect(new float[]{8f * s, 8f * s}, 0f));
            paint.setColor(Color.argb(95, Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)));
            c.drawCircle(cx, netCy, orbitR, paint);
            paint.setPathEffect(null);

            String[] defs = {"MODELS", "API", "CLOUD", "FAST", "SYNC", "CORE"};
            String[] tokens = ((scene.narration != null ? scene.narration : "") + " " + (scene.subtitle != null ? scene.subtitle : ""))
                    .replaceAll("[^a-zA-Z0-9 ]", " ").trim().split("\\s+");
            java.util.List<String> nodeLbls = new java.util.ArrayList<>();
            for (String tk : tokens) {
                if (tk.length() >= 3 && nodeLbls.size() < 6) nodeLbls.add(tk.toUpperCase(Locale.US));
            }
            int[] cols = {accentCol, Color.parseColor("#6366F1"), Color.parseColor("#34D399"),
                    Color.parseColor("#FBBF24"), Color.parseColor("#38BDF8"), Color.parseColor("#F472B6")};
            float pulseT = (p * 2.4f) % 1f;
            for (int k = 0; k < 6; k++) {
                double ang = (k / 6.0) * Math.PI * 2.0 - Math.PI * 0.5;
                float sx = cx + (float) (orbitR * Math.cos(ang));
                float sy = netCy + (float) (orbitR * Math.sin(ang));
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2.4f * s);
                paint.setColor(Color.argb(145, Color.red(cols[k]), Color.green(cols[k]), Color.blue(cols[k])));
                c.drawLine(cx, netCy, sx, sy, paint);

                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.argb((int) (220 * (1f - pulseT * 0.5f)), 255, 255, 255));
                c.drawCircle(cx + (sx - cx) * pulseT, netCy + (sy - netCy) * pulseT, 4.5f * s, paint);

                String lb = k < nodeLbls.size() ? nodeLbls.get(k) : defs[k];
                if (lb.length() > 8) lb = lb.substring(0, 8);
                rect.set(sx - 48f * s, sy - 20f * s, sx + 48f * s, sy + 20f * s);
                paint.setColor(Color.parseColor("#0B1224"));
                c.drawRoundRect(rect, 999f, 999f, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2f * s);
                paint.setColor(cols[k]);
                c.drawRoundRect(rect, 999f, 999f, paint);
                paint.setStyle(Paint.Style.FILL);
                textPaint.reset();
                textPaint.setAntiAlias(true);
                textPaint.setColor(Color.WHITE);
                textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
                textPaint.setTextSize(15f * s);
                textPaint.setTextAlign(Paint.Align.CENTER);
                c.drawText(lb, sx, sy + 5.5f * s, textPaint);
            }
            // Center hub orb
            paint.setColor(Color.parseColor("#070B14"));
            c.drawCircle(cx, netCy, 44f * s, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3.2f * s);
            paint.setColor(accentCol);
            c.drawCircle(cx, netCy, 44f * s, paint);
            paint.setStyle(Paint.Style.FILL);
            textPaint.setColor(accentCol);
            textPaint.setTextSize(16f * s);
            c.drawText("JARVIS", cx, netCy + 6f * s, textPaint);

            String head = (scene.subtitle != null && !scene.subtitle.trim().isEmpty()) ? scene.subtitle.trim() : script.title;
            prepLayoutPaint(Color.WHITE, 34f * s, Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            float boxW = w * 0.84f;
            StaticLayout sl = StaticLayout.Builder
                    .obtain(head, 0, Math.min(head.length(), 64), layoutPaint, (int) boxW)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .build();
            c.save();
            c.translate((w - boxW) * 0.5f, netCy + 195f * s);
            sl.draw(c);
            c.restore();
            return;
        }

        if ("kinetic_slam".equals(recipe)) {
            float sc = 0.86f + 0.14f * enter;
            c.save();
            c.scale(sc, sc, cx, cy);
            paint.reset();
            paint.setAntiAlias(true);
            paint.setShader(new RadialGradient(cx, cy, 320f * s,
                    Color.argb(115, Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)),
                    Color.TRANSPARENT, Shader.TileMode.CLAMP));
            c.drawCircle(cx, cy, 320f * s, paint);
            paint.setShader(null);
            String headline = (scene.subtitle != null && !scene.subtitle.trim().isEmpty()) ? scene.subtitle.trim() : scene.narration;
            if (headline != null && !headline.isEmpty()) {
                prepLayoutPaint(Color.argb((int) (255 * Math.min(1f, enter * 1.4f)), 255, 255, 255),
                        46f * s, Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
                layoutPaint.setShadowLayer(16f * s, 0f, 6f * s, Color.BLACK);
                float boxW = w * 0.84f;
                StaticLayout sl = StaticLayout.Builder
                        .obtain(headline.toUpperCase(Locale.US), 0, Math.min(headline.length(), 72), layoutPaint, (int) boxW)
                        .setAlignment(Layout.Alignment.ALIGN_CENTER)
                        .setLineSpacing(8f * s, 1.0f)
                        .build();
                c.save();
                c.translate((w - boxW) * 0.5f, cy - sl.getHeight() * 0.5f);
                sl.draw(c);
                c.restore();
            }
            c.restore();
            return;
        }

        if ("finale_group".equals(recipe)) {
            int count = Math.min(3, script.scenes.size());
            float grpW = Math.min(w * 0.88f, 620f * s);
            float cardW = grpW / 3.15f;
            float cardH = 220f * s;
            for (int k = 0; k < count; k++) {
                float slotEase = easeOutCubic((p * 2.5f) - k * 0.16f);
                float offX = (k - 1) * (cardW + 14f * s);
                float dy = (1f - slotEase) * 48f * s;
                float rot = (k - 1) * 5.5f * slotEase;
                StoryScript.Scene cs = script.scenes.get(k);
                c.save();
                c.translate(cx + offX, cy + dy);
                c.rotate(rot);
                rect.set(-cardW * 0.5f, -cardH * 0.5f, cardW * 0.5f, cardH * 0.5f);
                paint.reset();
                paint.setAntiAlias(true);
                paint.setShader(new LinearGradient(rect.left, rect.top, rect.right, rect.bottom,
                        Color.argb(236, 11, 18, 36), Color.argb(245, 7, 11, 20), Shader.TileMode.CLAMP));
                c.drawRoundRect(rect, 22f * s, 22f * s, paint);
                paint.setShader(null);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2.2f * s);
                paint.setColor(k == 1 ? accentCol : Color.argb(145, 255, 255, 255));
                c.drawRoundRect(rect, 22f * s, 22f * s, paint);
                paint.setStyle(Paint.Style.FILL);
                String lbl = (cs.subtitle != null && !cs.subtitle.trim().isEmpty()) ? cs.subtitle.trim() : cs.badge;
                if (lbl != null) {
                    prepLayoutPaint(Color.WHITE, 20f * s, Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
                    float bw = cardW - 22f * s;
                    StaticLayout sl = StaticLayout.Builder
                            .obtain(lbl, 0, Math.min(lbl.length(), 40), layoutPaint, (int) Math.max(40f, bw))
                            .setAlignment(Layout.Alignment.ALIGN_CENTER)
                            .build();
                    c.save();
                    c.translate(-bw * 0.5f, -sl.getHeight() * 0.5f);
                    sl.draw(c);
                    c.restore();
                }
                c.restore();
            }
            return;
        }

        float cardW = Math.min(w * 0.86f, 560f * s);
        float cardH = (h > w) ? 350f * s : 265f * s;
        float enterY = (1f - enter) * 34f * s;

        c.save();
        cam3d.save();
        cam3d.rotateY((1f - enter) * -6f);
        cam3d.rotateX(2.0f);
        cam3d.getMatrix(camMatrix);
        cam3d.restore();
        camMatrix.preTranslate(-cx, -(cy + enterY));
        camMatrix.postTranslate(cx, cy + enterY);
        c.concat(camMatrix);

        paint.reset();
        paint.setAntiAlias(true);
        paint.setShader(new RadialGradient(
                cx, cy + enterY, cardW * 0.68f,
                Color.argb((int) (85 + energy * 35), Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)),
                Color.TRANSPARENT, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy + enterY, cardW * 0.68f, paint);
        paint.setShader(null);

        rect.set(cx - cardW * 0.5f, cy - cardH * 0.5f + enterY, cx + cardW * 0.5f, cy + cardH * 0.5f + enterY);
        path.reset();
        path.addRoundRect(rect, 28f * s, 28f * s, Path.Direction.CW);

        paint.setShader(new LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                Color.argb(238, 11, 18, 36), Color.argb(246, 7, 11, 20),
                Shader.TileMode.CLAMP));
        c.drawPath(path, paint);
        paint.setShader(null);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2.2f * s);
        paint.setColor(Color.argb(175, Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)));
        c.drawPath(path, paint);
        paint.setStyle(Paint.Style.FILL);

        String badge = (scene.badge == null || scene.badge.trim().isEmpty())
                ? (idx == 0 ? "INTRO" : String.format(Locale.US, "STEP %02d", idx + 1))
                : scene.badge.trim().toUpperCase(Locale.US);
        float pillW = Math.min(cardW - 48f * s, (badge.length() * 14f + 44f) * s);
        RectF pill = new RectF(cx - pillW * 0.5f, rect.top + 22f * s, cx + pillW * 0.5f, rect.top + 56f * s);
        paint.setColor(Color.argb(46, Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)));
        c.drawRoundRect(pill, 18f * s, 18f * s, paint);

        textPaint.reset();
        textPaint.setAntiAlias(true);
        textPaint.setColor(accentCol);
        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        textPaint.setTextSize(17f * s);
        textPaint.setTextAlign(Paint.Align.CENTER);
        c.drawText(badge, cx, pill.centerY() + 6f * s, textPaint);

        if ("dot_matrix_100".equals(recipe)) {
            float prog = Math.min(1f, easeOutCubic(p * 1.45f));
            int lit = Math.max(12, Math.round(60 * prog));
            float gridW = cardW - 64f * s;
            float startX = rect.left + 32f * s;
            float startY = rect.top + 78f * s;
            float colGap = gridW / 12f;
            float rowGap = 28f * s;
            for (int r = 0; r < 5; r++) {
                for (int col = 0; col < 12; col++) {
                    int di = r * 12 + col;
                    boolean on = di < lit;
                    paint.setColor(di < 24 ? accentCol : (on ? Color.parseColor("#34D399") : Color.argb(38, 255, 255, 255)));
                    c.drawCircle(startX + col * colGap + colGap * 0.5f, startY + r * rowGap, 7.5f * s, paint);
                }
            }
            // Progress track bar below dot matrix
            RectF track = new RectF(rect.left + 32f * s, rect.bottom - 68f * s, rect.right - 32f * s, rect.bottom - 52f * s);
            paint.setColor(Color.argb(34, 255, 255, 255));
            c.drawRoundRect(track, 999f, 999f, paint);
            RectF fill = new RectF(track.left, track.top, track.left + track.width() * Math.max(0.24f, prog * 0.88f), track.bottom);
            paint.setColor(Color.parseColor("#10B981"));
            c.drawRoundRect(fill, 999f, 999f, paint);
            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(20f * s);
            textPaint.setTextAlign(Paint.Align.CENTER);
            String sub = scene.subtitle != null ? scene.subtitle.trim() : script.title;
            c.drawText(TextUtils.ellipsize(sub, textPaint, cardW - 52f * s, TextUtils.TruncateAt.END).toString(), cx, rect.bottom - 20f * s, textPaint);
        } else if ("metric_counter".equals(recipe)) {
            String srcTxt = (scene.subtitle + " " + scene.narration);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("([0-9]{1,4}(?:\\.[0-9]+)?)").matcher(srcTxt);
            float targetNum = m.find() ? Float.parseFloat(m.group(1)) : 100f;
            float animVal = targetNum * easeOutCubic(p / 0.55f);
            String numDisp = Math.round(animVal) + (srcTxt.contains("%") ? "%" : (srcTxt.contains("x") || srcTxt.contains("X") ? "x" : "+"));
            textPaint.reset();
            textPaint.setAntiAlias(true);
            textPaint.setColor(accentCol);
            textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            textPaint.setTextSize(68f * s);
            textPaint.setTextAlign(Paint.Align.CENTER);
            c.drawText(numDisp, cx, rect.centerY() - 8f * s, textPaint);

            float gx0 = rect.left + 44f * s;
            float gx1 = rect.right - 44f * s;
            float gyB = rect.bottom - 36f * s;
            float progLine = Math.min(1f, easeOutCubic(p / 0.65f));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(5f * s);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(accentCol);
            Path spark = new Path();
            spark.moveTo(gx0, gyB);
            float curX = gx0 + (gx1 - gx0) * progLine;
            float midX = gx0 + (curX - gx0) * 0.55f;
            spark.quadTo(midX, gyB - 28f * s * progLine, curX, gyB - 72f * s * progLine);
            c.drawPath(spark, paint);
            paint.setStyle(Paint.Style.FILL);
        } else if ("terminal_code".equals(recipe)) {
            RectF inner = new RectF(rect.left + 26f * s, rect.top + 72f * s, rect.right - 26f * s, rect.bottom - 24f * s);
            paint.setColor(Color.parseColor("#020617"));
            c.drawRoundRect(inner, 18f * s, 18f * s, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f * s);
            paint.setColor(Color.parseColor("#1E293B"));
            c.drawRoundRect(inner, 18f * s, 18f * s, paint);
            paint.setStyle(Paint.Style.FILL);
            int[] dots = {Color.parseColor("#EF4444"), Color.parseColor("#F59E0B"), Color.parseColor("#22C55E")};
            for (int d = 0; d < 3; d++) {
                paint.setColor(dots[d]);
                c.drawCircle(inner.left + (22f + d * 18f) * s, inner.top + 18f * s, 5.5f * s, paint);
            }
            String cmd = (scene.subtitle != null && !scene.subtitle.trim().isEmpty()) ? scene.subtitle.trim() : scene.narration;
            int visLen = Math.max(4, Math.round(cmd.length() * Math.min(1f, p * 1.45f)));
            String typed = "$ jarvis-os --exec\n✓ " + cmd.substring(0, Math.min(cmd.length(), visLen)) + ((Math.round(t * 6) % 2 == 0) ? "_" : "");
            prepLayoutPaint(Color.parseColor("#34D399"), 19f * s, Typeface.MONOSPACE);
            float tw = Math.max(80f, inner.width() - 44f * s);
            StaticLayout sl = StaticLayout.Builder
                    .obtain(typed, 0, typed.length(), layoutPaint, (int) tw)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(6f * s, 1.0f)
                    .build();
            c.save();
            c.translate(inner.left + 22f * s, inner.top + 38f * s);
            sl.draw(c);
            c.restore();
        } else if ("bento_stagger".equals(recipe)) {
            String src = (scene.narration != null && !scene.narration.trim().isEmpty()) ? scene.narration.trim() : scene.subtitle;
            String[] chunks = src.split("[,;.।]+");
            float tileTop = rect.top + 74f * s;
            float tileH = (cardH - 98f * s) / 3f - 8f * s;
            for (int k = 0; k < 3; k++) {
                float te = easeOutCubic((p * 2.4f) - k * 0.20f);
                float dy = (1f - te) * 20f * s;
                RectF tr = new RectF(rect.left + 26f * s, tileTop + k * (tileH + 10f * s) + dy,
                        rect.right - 26f * s, tileTop + k * (tileH + 10f * s) + tileH + dy);
                paint.setColor(Color.argb((int) (46 * te), 30, 41, 59));
                c.drawRoundRect(tr, 14f * s, 14f * s, paint);
                paint.setColor(Color.argb((int) (220 * te), 16, 185, 129));
                c.drawCircle(tr.left + 24f * s, tr.centerY(), 11f * s, paint);
                textPaint.reset();
                textPaint.setAntiAlias(true);
                textPaint.setColor(Color.argb((int) (250 * te), 4, 8, 20));
                textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
                textPaint.setTextSize(14f * s);
                textPaint.setTextAlign(Paint.Align.CENTER);
                c.drawText("✓", tr.left + 24f * s, tr.centerY() + 5f * s, textPaint);

                String seg = (k < chunks.length && !chunks[k].trim().isEmpty()) ? chunks[k].trim() : (k == 0 ? scene.subtitle : badge);
                if (seg != null && !seg.isEmpty()) {
                    textPaint.setColor(Color.argb((int) (245 * te), 248, 250, 252));
                    textPaint.setTextSize(19f * s);
                    textPaint.setTextAlign(Paint.Align.LEFT);
                    String cut = TextUtils.ellipsize(seg, textPaint, tr.width() - 62f * s, TextUtils.TruncateAt.END).toString();
                    c.drawText(cut, tr.left + 48f * s, tr.centerY() + 7f * s, textPaint);
                }
            }
        } else if ("split_compare".equals(recipe)) {
            String src = (scene.narration != null && !scene.narration.trim().isEmpty()) ? scene.narration.trim() : scene.subtitle;
            String[] pts = src.split("[,;.।]+");
            String topTxt = (pts.length > 0 && !pts[0].trim().isEmpty()) ? pts[0].trim() : (scene.subtitle != null ? scene.subtitle : "STAGE #01");
            String botTxt = (pts.length > 1 && !pts[1].trim().isEmpty()) ? pts[1].trim() : script.title;

            RectF topBox = new RectF(rect.left + 28f * s, rect.top + 78f * s, rect.right - 28f * s, rect.top + 148f * s);
            RectF botBox = new RectF(rect.left + 28f * s, rect.top + 196f * s, rect.right - 28f * s, rect.top + 266f * s);
            paint.setColor(Color.argb(42, 245, 158, 11));
            c.drawRoundRect(topBox, 16f * s, 16f * s, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.8f * s);
            paint.setColor(Color.parseColor("#F59E0B"));
            c.drawRoundRect(topBox, 16f * s, 16f * s, paint);
            paint.setStyle(Paint.Style.FILL);

            paint.setColor(Color.argb((int) (55 * enter), 16, 185, 129));
            c.drawRoundRect(botBox, 16f * s, 16f * s, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(Color.parseColor("#10B981"));
            c.drawRoundRect(botBox, 16f * s, 16f * s, paint);
            paint.setStyle(Paint.Style.FILL);

            textPaint.reset();
            textPaint.setAntiAlias(true);
            textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            textPaint.setTextSize(20f * s);
            textPaint.setTextAlign(Paint.Align.LEFT);
            textPaint.setColor(Color.WHITE);
            c.drawText(TextUtils.ellipsize(topTxt, textPaint, topBox.width() - 36f * s, TextUtils.TruncateAt.END).toString(),
                    topBox.left + 18f * s, topBox.centerY() + 7f * s, textPaint);
            c.drawText(TextUtils.ellipsize(botTxt, textPaint, botBox.width() - 36f * s, TextUtils.TruncateAt.END).toString(),
                    botBox.left + 18f * s, botBox.centerY() + 7f * s, textPaint);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTextSize(26f * s);
            textPaint.setColor(accentCol);
            c.drawText("↓", cx, 180f * s + rect.top, textPaint);
        } else {
            String headline = (scene.subtitle != null && !scene.subtitle.trim().isEmpty()) ? scene.subtitle.trim() : scene.narration;
            if (headline != null && !headline.isEmpty()) {
                prepLayoutPaint(Color.WHITE, 34f * s, Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
                float boxW = cardW - 56f * s;
                StaticLayout sl = StaticLayout.Builder
                        .obtain(headline, 0, Math.min(headline.length(), 84), layoutPaint, (int) Math.max(80f, boxW))
                        .setAlignment(Layout.Alignment.ALIGN_CENTER)
                        .setLineSpacing(6f * s, 1.0f)
                        .build();
                c.save();
                c.translate(cx - boxW * 0.5f, rect.centerY() - sl.getHeight() * 0.42f + 10f * s);
                sl.draw(c);
                c.restore();
            }
        }
        c.restore();
    }

    private void drawGlassStudioCard(
        Canvas c, int w, int h, float cx, float cy, float s, float t, float p,
        StoryScript.Scene scene, int accentCol, float energy
    ) {
        float cardW = Math.min(w * 0.84f, 520f * s);
        float cardH = (h > w) ? 310f * s : 240f * s;
        float bobY = (float) Math.sin(t * 2.2) * 8f * s;
        float tiltDeg = (float) Math.sin(t * 1.4) * 2.4f;

        c.save();
        cam3d.save();
        cam3d.rotateY((p - 0.5f) * 9f);
        cam3d.rotateX(3.5f);
        cam3d.getMatrix(camMatrix);
        cam3d.restore();
        camMatrix.preTranslate(-cx, -(cy + bobY));
        camMatrix.postTranslate(cx, cy + bobY);
        c.concat(camMatrix);
        c.rotate(tiltDeg, cx, cy + bobY);

        // Ambient glow behind card
        paint.reset();
        paint.setAntiAlias(true);
        paint.setShader(new RadialGradient(
                cx, cy + bobY, cardW * 0.68f,
                Color.argb((int) (105 + energy * 45), Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)),
                Color.TRANSPARENT, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy + bobY, cardW * 0.68f, paint);
        paint.setShader(null);

        // Frosted glass panel
        rect.set(cx - cardW * 0.5f, cy - cardH * 0.5f + bobY, cx + cardW * 0.5f, cy + cardH * 0.5f + bobY);
        paint.setShader(new LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                Color.argb(225, 16, 23, 42), Color.argb(235, 9, 13, 28),
                Shader.TileMode.CLAMP));
        c.drawRoundRect(rect, 32f * s, 32f * s, paint);
        paint.setShader(null);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2.6f * s);
        paint.setColor(Color.argb(190, Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)));
        c.drawRoundRect(rect, 32f * s, 32f * s, paint);
        paint.setStyle(Paint.Style.FILL);

        // Subtle pill tag from scene badge
        String badge = (scene.badge == null || scene.badge.trim().isEmpty()) ? "HIGHLIGHT" : scene.badge.trim().toUpperCase(Locale.US);
        float pillW = Math.min(cardW - 48f * s, (badge.length() * 14f + 44f) * s);
        RectF pill = new RectF(cx - pillW * 0.5f, rect.top + 30f * s, cx + pillW * 0.5f, rect.top + 68f * s);
        paint.setColor(Color.argb(52, Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)));
        c.drawRoundRect(pill, 19f * s, 19f * s, paint);

        textPaint.reset();
        textPaint.setAntiAlias(true);
        textPaint.setColor(accentCol);
        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        textPaint.setTextSize(19f * s);
        textPaint.setTextAlign(Paint.Align.CENTER);
        c.drawText(badge, cx, pill.centerY() + 7f * s, textPaint);

        // Bold Hero Title / Subtitle inside glass showcase
        String headline = (scene.subtitle != null && !scene.subtitle.trim().isEmpty()) ? scene.subtitle.trim() : scene.narration;
        if (headline != null && !headline.isEmpty()) {
            prepLayoutPaint(Color.WHITE, 34f * s, Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            float boxW = cardW - 56f * s;
            StaticLayout sl = StaticLayout.Builder
                    .obtain(headline, 0, Math.min(headline.length(), 84), layoutPaint, (int) Math.max(80f, boxW))
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(6f * s, 1.0f)
                    .build();
            c.save();
            c.translate(cx - boxW * 0.5f, rect.centerY() - sl.getHeight() * 0.42f + 10f * s);
            sl.draw(c);
            c.restore();
        }
        c.restore();
    }

    private boolean drawKaraokeCaption(
        Canvas c, int w, int h, float s, float tSec,
        List<EdgeTtsV2.WordTiming> words, String capMode, int accentCol
    ) {
        if (words == null || words.isEmpty()) return false;
        int activeIdx = -1;
        for (int i = 0; i < words.size(); i++) {
            EdgeTtsV2.WordTiming wt = words.get(i);
            if (tSec >= wt.startSec - 0.04f && tSec <= wt.endSec + 0.08f) {
                activeIdx = i;
                break;
            }
            if (wt.startSec <= tSec) activeIdx = i;
        }
        if (activeIdx < 0) return false;

        int winSize = 3;
        int start = (activeIdx / winSize) * winSize;
        int end = Math.min(words.size(), start + winSize);
        if (start >= end) return false;

        float fontSize = (h > w) ? 39f * s : 33f * s;
        float wordGap = 20f * s;
        float activePadX = 14f * s;
        float baseY = "top_hook".equals(capMode) ? (h * 0.16f) : ((h > w) ? h * 0.84f : h * 0.85f);

        textPaint.reset();
        textPaint.setAntiAlias(true);
        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        textPaint.setTextSize(fontSize);

        float[] ww = new float[end - start];
        float totalW = 0f;
        for (int i = start; i < end; i++) {
            boolean isSpoken = (i == activeIdx);
            ww[i - start] = textPaint.measureText(words.get(i).word);
            totalW += ww[i - start] + (isSpoken ? activePadX * 2f : 0f);
            if (i + 1 < end) totalW += wordGap;
        }

        // Fit proportionally so 3 words + active pill never clip edges or touch each other
        float maxRowW = w * 0.88f;
        if (totalW > maxRowW && totalW > 0f) {
            float shrink = maxRowW / totalW;
            fontSize *= shrink;
            wordGap *= shrink;
            activePadX *= shrink;
            textPaint.setTextSize(fontSize);
            totalW = 0f;
            for (int i = start; i < end; i++) {
                boolean isSpoken = (i == activeIdx);
                ww[i - start] = textPaint.measureText(words.get(i).word);
                totalW += ww[i - start] + (isSpoken ? activePadX * 2f : 0f);
                if (i + 1 < end) totalW += wordGap;
            }
        }

        float x = (w - totalW) * 0.5f;
        float pillPadY = 12f * s;
        for (int i = start; i < end; i++) {
            boolean isSpoken = (i == activeIdx);
            String tok = words.get(i).word;
            float wWidth = ww[i - start];
            float slotW = wWidth + (isSpoken ? activePadX * 2f : 0f);

            if (isSpoken) {
                rect.set(x, baseY - fontSize - pillPadY * 0.35f, x + slotW, baseY + pillPadY * 1.15f);
                paint.reset();
                paint.setAntiAlias(true);
                paint.setColor(Color.argb(236, 6, 17, 36));
                c.drawRoundRect(rect, 14f * s, 14f * s, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2.4f * s);
                paint.setColor(accentCol);
                c.drawRoundRect(rect, 14f * s, 14f * s, paint);
                paint.setStyle(Paint.Style.FILL);
            }

            float drawX = x + (isSpoken ? activePadX : 0f);
            textPaint.setTextAlign(Paint.Align.LEFT);
            // Crisp dark outline stroke behind every word for legibility over any background
            textPaint.setStyle(Paint.Style.STROKE);
            textPaint.setStrokeWidth(5f * s);
            textPaint.setColor(Color.parseColor("#020617"));
            c.drawText(tok, drawX, baseY, textPaint);

            textPaint.setStyle(Paint.Style.FILL);
            textPaint.setColor(isSpoken ? Color.WHITE : Color.parseColor("#F1F5F9"));
            c.drawText(tok, drawX, baseY, textPaint);

            x += slotW + wordGap;
        }

        // Subtle studio handle under bottom caption matching jarvis_os_reel.mp4
        textPaint.reset();
        textPaint.setAntiAlias(true);
        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        textPaint.setTextSize(12.5f * s);
        textPaint.setLetterSpacing(0.14f);
        textPaint.setColor(Color.argb(115, 255, 255, 255));
        textPaint.setTextAlign(Paint.Align.CENTER);
        c.drawText("@JARVIS.STUDIO", w * 0.5f, baseY + 42f * s, textPaint);
        return true;
    }
}
