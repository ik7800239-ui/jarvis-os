package com.israil.jarvisos.media;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;

import com.israil.jarvisos.AgentNativeEngine;
import com.israil.jarvisos.JarvisRuntimeHost;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Universal Preview Video Style Cloner for JarvisOS.
 * Inspects ANY reference video file or link (Instagram Reel, YouTube Shorts/Watch, TikTok, or Web)
 * by extracting real video keyframes, color palette, aspect, cut speed, captions, and Vision AI
 * style blueprints so generated videos mirror the preview clip's aesthetic and pacing cleanly.
 */
public class VideoStyleCloner {

    public static class StyleBlueprint {
        public String styleArchetype = "clean_cinematic"; // clean_cinematic | kinetic_karaoke | faceless_dark | cartoon_story | tech_hud | news_alert | minimal_aesthetic
        public String captionStyle = "center_pop";        // center_pop | lower_third | top_hook | minimal | none
        public boolean showTopHeader = false;
        public boolean showEqualizer = false;
        public boolean showParticles = true;
        public String motionStyle = "smooth_drift";       // fast_cut | ken_burns | smooth_drift | pulse_beat
        public int colorBgTop = Color.parseColor("#0B1020");
        public int colorBgBottom = Color.parseColor("#1E1B4B");
        public int colorAccent = Color.parseColor("#22D3EE");
        public int colorText = Color.WHITE;
        public int suggestedTheme = StoryScript.THEME_3D_CITY;
        public int suggestedFormat = StoryScript.FORMAT_STORY;
        public int suggestedBgm = 2;
        public float cutEnergy = 0.14f;
        public String summaryContext = "";
        public final List<byte[]> referenceFrames = new ArrayList<>();
    }

    public static class CloneResult {
        public StyleBlueprint blueprint = new StyleBlueprint();
        public StoryScript script;
    }

    public static CloneResult cloneAndBuildScript(
            Context ctx,
            MediaPrefsAdapter prefs,
            AgentNativeEngine engine,
            String topicPrompt,
            String referenceUrl,
            String localVideoPath,
            List<byte[]> extraFrames
    ) {
        CloneResult out = new CloneResult();
        StyleBlueprint bp = new StyleBlueprint();
        bp.suggestedTheme = prefs != null ? prefs.getTheme() : StoryScript.THEME_3D_CITY;
        bp.suggestedFormat = prefs != null ? prefs.getContentFormat() : StoryScript.FORMAT_STORY;
        bp.suggestedBgm = prefs != null ? prefs.getBgm() : 2;
        out.blueprint = bp;

        String cleanTopic = topicPrompt == null ? "" : topicPrompt.trim();
        String refUrl = referenceUrl == null ? "" : referenceUrl.trim();
        StringBuilder refContext = new StringBuilder();
        String refTitle = "";
        String motionHint = "";

        if (extraFrames != null && !extraFrames.isEmpty()) {
            for (int i = 0; i < Math.min(6, extraFrames.size()); i++) {
                byte[] f = extraFrames.get(i);
                if (f != null && f.length > 0) bp.referenceFrames.add(f);
            }
        }

        // 1. Inspect attached local reference video if available
        if (localVideoPath != null && !localVideoPath.trim().isEmpty()) {
            File lf = new File(localVideoPath.trim());
            if (lf.isFile()) {
                inspectVideoFileIntoBlueprint(lf, bp, refContext);
            }
        }

        // 2. Inspect URL via Bridge (/api/media/inspect_url for yt-dlp/ffmpeg real frames) or on-device fallback
        if (!refUrl.isEmpty() && refUrl.startsWith("http")) {
            boolean gotBridgeMedia = false;
            try {
                AgentNativeEngine eng = engine != null ? engine : (JarvisRuntimeHost.getIfCreated() != null ? JarvisRuntimeHost.getIfCreated().engine : null);
                String bridge = eng != null ? eng.getActiveBridgeBaseUrl() : "";
                if (!bridge.isEmpty()) {
                    JSONObject insp = eng.bridgePostAt(bridge, "/api/media/inspect_url",
                            new JSONObject().put("url", refUrl).put("max_frames", 6), 22000);
                    if (insp != null && insp.optBoolean("ok", false)) {
                        gotBridgeMedia = true;
                        refTitle = insp.optString("title", "");
                        motionHint = insp.optString("motion_hint", "");
                        if (!refTitle.isEmpty()) refContext.append("Reference Title: ").append(refTitle).append("\n");
                        if (!insp.optString("description", "").isEmpty()) {
                            refContext.append("Description/Hook: ").append(insp.optString("description")).append("\n");
                        }
                        if (!insp.optString("transcript", "").isEmpty()) {
                            refContext.append("Spoken Script/Captions: ").append(insp.optString("transcript")).append("\n");
                        }
                        JSONArray frs = insp.optJSONArray("frames");
                        if (frs != null) {
                            for (int i = 0; i < Math.min(6, frs.length()); i++) {
                                String b64 = frs.optString(i, "");
                                if (!b64.isEmpty()) {
                                    byte[] raw = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                                    if (raw != null && raw.length > 0 && bp.referenceFrames.size() < 6) {
                                        bp.referenceFrames.add(raw);
                                    }
                                }
                            }
                        }
                        JSONObject pal = insp.optJSONObject("palette");
                        if (pal != null) {
                            applyHexPalette(bp, pal.optString("bg_top", ""), pal.optString("bg_bottom", ""), pal.optString("accent", ""));
                        }
                    }
                }
            } catch (Exception ignored) {}

            if (!gotBridgeMedia || bp.referenceFrames.isEmpty()) {
                try {
                    JSONObject linkInfo = MediaLinkAnalyzer.analyzeUrlSmart(refUrl, 12000);
                    if (linkInfo.optBoolean("success", false)) {
                        if (refTitle.isEmpty()) refTitle = linkInfo.optString("title", "");
                        if (!linkInfo.optString("summary", "").isEmpty()) {
                            refContext.append(linkInfo.optString("summary")).append("\n");
                        }
                        String ogVid = linkInfo.optString("ogVideoUrl", "");
                        if (!ogVid.isEmpty() && ctx != null && bp.referenceFrames.isEmpty()) {
                            File tmp = new File(ctx.getCacheDir(), "ref_clip_" + System.currentTimeMillis() + ".mp4");
                            try {
                                Map<String, String> wh = new HashMap<>();
                                wh.put("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36");
                                if (HttpJson.downloadToFile(ogVid, wh, tmp, 18000) && tmp.length() > 4096 && tmp.length() < 20_000_000L) {
                                    inspectVideoFileIntoBlueprint(tmp, bp, refContext);
                                }
                            } finally {
                                try { if (tmp.exists()) tmp.delete(); } catch (Exception ignored) {}
                            }
                        }
                        String thumbUrl = linkInfo.optString("thumbnailUrl", "");
                        if (!thumbUrl.isEmpty() && bp.referenceFrames.isEmpty()) {
                            byte[] jpg = HttpJson.downloadBytes(thumbUrl, null, 9000, 3_000_000);
                            if (jpg != null && jpg.length > 512) bp.referenceFrames.add(jpg);
                        }
                    }
                } catch (Exception ignored) {}
            }
        }

        // 3. Extract pixel palette & frame cut delta metrics directly from frames
        analyzeFramePixelsAndMotion(bp, motionHint);
        bp.summaryContext = refContext.toString();

        // 4. Ask Vision/Text AI to generate a cloned style blueprint + 4..6 custom paced scenes
        int durSec = prefs != null ? prefs.getDurationSec() : 16;
        String langName = (prefs != null && "en".equalsIgnoreCase(prefs.getLang()))
                ? "English"
                : "Hindi / natural crisp Hinglish";
        String userGoal = cleanTopic.isEmpty()
                ? (refTitle.isEmpty() ? "Create an original high-retention video mirroring the exact visual mood and pacing of the preview" : refTitle)
                : cleanTopic;

        if (AiProviderClient.hasAnyRemoteProvider(prefs)) {
            try {
                String prompt = "You are JarvisOS Master Video Director & Style Cloner.\n"
                        + "Inspect the attached preview video frames and metadata carefully, then design a NEW ~"
                        + durSec + "s video script in " + langName + " matching the EXACT visual mood, editing speed, "
                        + "caption style, and framing aesthetic of the preview.\n"
                        + "Target Topic / User Instruction: " + userGoal + "\n"
                        + (refContext.length() > 0 ? ("\nReference Metadata:\n" + trimStr(refContext.toString(), 2000) + "\n") : "")
                        + "\nReturn STRICT JSON ONLY (no markdown):\n"
                        + "{\n"
                        + "  \"title\": \"catchy short title\",\n"
                        + "  \"style_archetype\": \"clean_cinematic|kinetic_karaoke|faceless_dark|cartoon_story|tech_hud|news_alert|minimal_aesthetic\",\n"
                        + "  \"caption_style\": \"center_pop|lower_third|top_hook|minimal|none\",\n"
                        + "  \"show_top_header\": false,\n"
                        + "  \"show_equalizer\": false,\n"
                        + "  \"show_particles\": true,\n"
                        + "  \"motion_style\": \"fast_cut|ken_burns|smooth_drift|pulse_beat\",\n"
                        + "  \"bgm_mood\": 1,\n"
                        + "  \"theme\": 0,\n"
                        + "  \"contentFormat\": 0,\n"
                        + "  \"bg_hex_top\": \"#0B1020\",\n"
                        + "  \"bg_hex_bottom\": \"#1E1B4B\",\n"
                        + "  \"accent_hex\": \"#22D3EE\",\n"
                        + "  \"scenes\": [\n"
                        + "    {\"badge\":\"HOOK\",\"duration_weight\":0.22,\"narration\":\"spoken voiceover line\",\"subtitle\":\"2-5 bold words\",\"visual\":\"detailed English photoreal/3D scene prompt matching the reference look, camera & lighting, zero text\"}\n"
                        + "  ]\n"
                        + "}\n"
                        + "Include 4 to 6 scenes suited to the reference video's rhythm. Use clean original wording (never clone trademarks verbatim).";

                String raw = AiProviderClient.generateVisionOrText(prefs, prompt, bp.referenceFrames, 28000);
                if (raw != null && !raw.trim().isEmpty()) {
                    String cln = raw.replace("```json", "").replace("```", "").trim();
                    int a = cln.indexOf('{');
                    int b = cln.lastIndexOf('}');
                    if (a >= 0 && b > a) {
                        JSONObject j = new JSONObject(cln.substring(a, b + 1));
                        parseBlueprintJson(j, bp);
                        StoryScript sc = StoryScript.parseJson(j.toString(), prefs);
                        if (sc != null && !sc.scenes.isEmpty()) {
                            sc.blueprint = bp;
                            sc.theme = bp.suggestedTheme;
                            sc.bgmMood = bp.suggestedBgm;
                            if (prefs != null) prefs.setCustomScriptJson(sc.toJson());
                            out.script = sc;
                            return out;
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        // Fallback if AI offline or malformed: preserve cloned palette/caption/motion blueprint cleanly!
        String fallbackTopic = userGoal + (refTitle.isEmpty() ? "" : (" (" + refTitle + ")"));
        StoryScript fallback = null;
        if (AiProviderClient.hasAnyRemoteProvider(prefs)) {
            fallback = StoryScript.generateWithGeminiTopic(prefs, fallbackTopic, bp.suggestedTheme);
        }
        if (fallback == null) {
            int fmt = prefs != null ? prefs.getContentFormat() : StoryScript.FORMAT_STORY;
            fallback = StoryScript.generateForContentFormat(prefs, fmt, userGoal);
        }
        fallback.blueprint = bp;
        out.script = fallback;
        return out;
    }

    private static void inspectVideoFileIntoBlueprint(File f, StyleBlueprint bp, StringBuilder ctxSb) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            String durS = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            String wS = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String hS = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            long durMs = durS != null ? Long.parseLong(durS) : 8000L;
            ctxSb.append("Preview Video Clip: ").append(f.getName())
                    .append(" (").append(Math.max(1, durMs / 1000)).append("s");
            if (wS != null && hS != null) ctxSb.append(", ").append(wS).append("x").append(hS);
            ctxSb.append(")\n");

            long durUs = Math.max(1_000_000L, durMs * 1000L);
            double[] pcts = {0.06, 0.24, 0.42, 0.60, 0.78, 0.92};
            for (double p : pcts) {
                if (bp.referenceFrames.size() >= 6) break;
                Bitmap b = mmr.getFrameAtTime((long) (durUs * p), MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (b != null) {
                    byte[] jpg = compressFrame(b, 512, 74);
                    b.recycle();
                    if (jpg != null) bp.referenceFrames.add(jpg);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
    }

    private static void analyzeFramePixelsAndMotion(StyleBlueprint bp, String motionHint) {
        if (bp.referenceFrames.isEmpty()) return;
        try {
            List<int[]> frameThumbs = new ArrayList<>();
            long topR = 0, topG = 0, topB = 0, topN = 0;
            long botR = 0, botG = 0, botB = 0, botN = 0;
            int bestAccent = Color.parseColor("#22D3EE");
            float bestSatScore = -1f;

            for (byte[] jpg : bp.referenceFrames) {
                Bitmap raw = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
                if (raw == null) continue;
                Bitmap tiny = Bitmap.createScaledBitmap(raw, 24, 24, true);
                if (tiny != raw) raw.recycle();
                int[] px = new int[24 * 24];
                tiny.getPixels(px, 0, 24, 0, 0, 24, 24);
                tiny.recycle();
                frameThumbs.add(px);

                float[] hsv = new float[3];
                for (int y = 0; y < 24; y++) {
                    for (int x = 0; x < 24; x++) {
                        int c = px[y * 24 + x];
                        int r = Color.red(c), g = Color.green(c), b = Color.blue(c);
                        if (y < 8) { topR += r; topG += g; topB += b; topN++; }
                        else if (y >= 16) { botR += r; botG += g; botB += b; botN++; }
                        Color.colorToHSV(c, hsv);
                        float score = hsv[1] * (0.4f + hsv[2] * 0.6f);
                        if (score > bestSatScore && hsv[2] > 0.25f) {
                            bestSatScore = score;
                            bestAccent = c;
                        }
                    }
                }
            }

            if (topN > 0 && botN > 0) {
                // Slightly deepen background colors so white overlay text retains high legibility
                bp.colorBgTop = Color.rgb(
                        (int) Math.min(220, (topR / topN) * 0.72),
                        (int) Math.min(220, (topG / topN) * 0.72),
                        (int) Math.min(220, (topB / topN) * 0.72));
                bp.colorBgBottom = Color.rgb(
                        (int) Math.min(210, (botR / botN) * 0.68),
                        (int) Math.min(210, (botG / botN) * 0.68),
                        (int) Math.min(210, (botB / botN) * 0.68));
                if (bestSatScore > 0.22f) bp.colorAccent = bestAccent;
            }

            if (frameThumbs.size() >= 2) {
                double diffSum = 0;
                for (int i = 1; i < frameThumbs.size(); i++) {
                    int[] a = frameThumbs.get(i - 1);
                    int[] b = frameThumbs.get(i);
                    long d = 0;
                    for (int k = 0; k < a.length; k++) {
                        d += Math.abs(Color.red(a[k]) - Color.red(b[k]))
                                + Math.abs(Color.green(a[k]) - Color.green(b[k]))
                                + Math.abs(Color.blue(a[k]) - Color.blue(b[k]));
                    }
                    diffSum += d / (a.length * 765.0);
                }
                bp.cutEnergy = (float) (diffSum / (frameThumbs.size() - 1));
                if ("fast_cut".equals(motionHint) || bp.cutEnergy > 0.21f) {
                    bp.motionStyle = "fast_cut";
                    bp.captionStyle = "center_pop";
                    bp.showTopHeader = false;
                } else if (bp.cutEnergy > 0.12f) {
                    bp.motionStyle = "pulse_beat";
                    bp.captionStyle = "center_pop";
                } else {
                    bp.motionStyle = "ken_burns";
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void parseBlueprintJson(JSONObject j, StyleBlueprint bp) {
        if (j == null || bp == null) return;
        bp.styleArchetype = j.optString("style_archetype", bp.styleArchetype);
        bp.captionStyle = j.optString("caption_style", bp.captionStyle);
        if (j.has("show_top_header")) bp.showTopHeader = j.optBoolean("show_top_header", bp.showTopHeader);
        if (j.has("show_equalizer")) bp.showEqualizer = j.optBoolean("show_equalizer", bp.showEqualizer);
        if (j.has("show_particles")) bp.showParticles = j.optBoolean("show_particles", bp.showParticles);
        bp.motionStyle = j.optString("motion_style", bp.motionStyle);
        if (j.has("bgm_mood")) bp.suggestedBgm = Math.max(0, Math.min(3, j.optInt("bgm_mood", bp.suggestedBgm)));
        if (j.has("theme")) bp.suggestedTheme = Math.max(0, Math.min(5, j.optInt("theme", bp.suggestedTheme)));
        if (j.has("contentFormat")) bp.suggestedFormat = Math.max(0, Math.min(5, j.optInt("contentFormat", bp.suggestedFormat)));
        applyHexPalette(bp, j.optString("bg_hex_top", ""), j.optString("bg_hex_bottom", ""), j.optString("accent_hex", ""));
    }

    private static void applyHexPalette(StyleBlueprint bp, String topHex, String botHex, String accHex) {
        try { if (topHex != null && topHex.startsWith("#")) bp.colorBgTop = Color.parseColor(topHex.trim()); } catch (Exception ignored) {}
        try { if (botHex != null && botHex.startsWith("#")) bp.colorBgBottom = Color.parseColor(botHex.trim()); } catch (Exception ignored) {}
        try { if (accHex != null && accHex.startsWith("#")) bp.colorAccent = Color.parseColor(accHex.trim()); } catch (Exception ignored) {}
    }

    private static byte[] compressFrame(Bitmap bmp, int maxDim, int quality) {
        try {
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w <= 0 || h <= 0) return null;
            Bitmap target = bmp;
            if (Math.max(w, h) > maxDim) {
                float sc = maxDim / (float) Math.max(w, h);
                target = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(w * sc)), Math.max(1, Math.round(h * sc)), true);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            target.compress(Bitmap.CompressFormat.JPEG, quality, bos);
            if (target != bmp) target.recycle();
            return bos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String trimStr(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
