package com.israil.jarvisos.media;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Multi-Provider AI & Free 2D Video Engine for Auto2D Studio.
 * Supports:
 * - auto_cascade (Smart Auto Fallback)
 * - auto2d_pro (Offline 2D/3D Procedural Pro)
 * - pollinations_motion (100% Free No-Key AI Art -> 2D Motion)
 * - wikimedia_stock (100% Free No-Key Public Domain Media -> 2D Motion)
 * - pexels_stock (Free Pexels HD Video API)
 * - pixabay_stock (Free Pixabay HD Video API)
 * - hf_video (HuggingFace Inference Text-to-Video API)
 * - gemini_veo (Google Veo predictLongRunning API)
 * - custom_video_api (Custom AI Video REST API)
 */
public class VideoProviderEngine {

    public static class ClipSampler {
        private MediaMetadataRetriever mmr;
        private long durationMs = 4000L;
        private long lastBucket = -1L;
        private Bitmap cachedBmp;
        private final List<Bitmap> stripFrames = new ArrayList<>();
        private boolean broken = false;

        public ClipSampler(File mp4) {
            try {
                mmr = new MediaMetadataRetriever();
                mmr.setDataSource(mp4.getAbsolutePath());
                String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) durationMs = Math.max(500L, Long.parseLong(d));
                predecodeSmoothStrip();
            } catch (Exception e) {
                broken = true;
                close();
            }
        }

        private void predecodeSmoothStrip() {
            if (mmr == null) return;
            final int targetFrames = 24;
            final long windowMs = Math.min(durationMs, 3600L);
            final long tDeadline = System.currentTimeMillis() + 3200L;
            for (int i = 0; i < targetFrames; i++) {
                if (System.currentTimeMillis() > tDeadline && stripFrames.size() >= 6) break;
                long posMs = (long) ((i / (double) Math.max(1, targetFrames - 1)) * Math.max(400L, windowMs - 60L));
                Bitmap frame = decodeScaledFrame(posMs * 1000L);
                if (frame != null && !frame.isRecycled()) {
                    stripFrames.add(frame);
                }
            }
            if (stripFrames.size() >= 4) {
                try { mmr.release(); } catch (Exception ignored) {}
                mmr = null;
            }
        }

        private Bitmap decodeScaledFrame(long posUs) {
            if (mmr == null) return null;
            Bitmap raw = null;
            try {
                if (android.os.Build.VERSION.SDK_INT >= 27) {
                    raw = mmr.getScaledFrameAtTime(posUs, MediaMetadataRetriever.OPTION_CLOSEST, 640, 640);
                }
                if (raw == null) {
                    raw = mmr.getFrameAtTime(posUs, MediaMetadataRetriever.OPTION_CLOSEST);
                }
                if (raw == null) {
                    raw = mmr.getFrameAtTime(posUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                }
            } catch (Throwable ignored) {}
            if (raw == null || raw.isRecycled()) return null;
            int w = raw.getWidth();
            int h = raw.getHeight();
            int maxDim = Math.max(w, h);
            if (maxDim > 640) {
                float sc = 640f / maxDim;
                Bitmap scaled = Bitmap.createScaledBitmap(raw, Math.max(32, Math.round(w * sc)), Math.max(32, Math.round(h * sc)), true);
                if (scaled != raw) raw.recycle();
                return scaled;
            }
            return raw;
        }

        public Bitmap sampleAt(float sceneProgress) {
            float p = Math.max(0f, Math.min(0.999f, sceneProgress));
            if (!stripFrames.isEmpty()) {
                int idx = Math.min(stripFrames.size() - 1, Math.max(0, Math.round(p * (stripFrames.size() - 1))));
                Bitmap b = stripFrames.get(idx);
                if (b != null && !b.isRecycled()) return b;
            }
            if (broken || mmr == null) return null;
            long posMs = (long) (p * durationMs);
            long bucket = posMs / 80L; // ~12.5fps smooth fallback when strip unavailable
            if (bucket == lastBucket && cachedBmp != null && !cachedBmp.isRecycled()) {
                return cachedBmp;
            }
            try {
                Bitmap raw = decodeScaledFrame(posMs * 1000L);
                if (raw != null) {
                    if (cachedBmp != null && !cachedBmp.isRecycled()) cachedBmp.recycle();
                    cachedBmp = raw;
                    lastBucket = bucket;
                }
            } catch (Exception ignored) {}
            return cachedBmp;
        }

        public void close() {
            for (Bitmap b : stripFrames) {
                if (b != null && !b.isRecycled()) {
                    try { b.recycle(); } catch (Exception ignored) {}
                }
            }
            stripFrames.clear();
            if (cachedBmp != null && !cachedBmp.isRecycled()) {
                try { cachedBmp.recycle(); } catch (Exception ignored) {}
            }
            cachedBmp = null;
            if (mmr != null) {
                try { mmr.release(); } catch (Exception ignored) {}
                mmr = null;
            }
        }
    }

    public static final int MAX_SCENES = 12;

    public static class PreparedMedia {
        public String providerUsed = "auto3d_pro";
        public String providerLabel = "JarvisOS Media GPU Engine";
        public boolean hasBackdrops = false;
        public final Bitmap[] sceneImages = new Bitmap[MAX_SCENES];
        public final ClipSampler[] sceneClips = new ClipSampler[MAX_SCENES];
        public final String[] sceneStickerUrls = new String[MAX_SCENES];
        public final List<File> tempFiles = new ArrayList<>();

        public boolean hasAnyBackdrop() {
            for (int i = 0; i < MAX_SCENES; i++) {
                if (sceneClips[i] != null) return true;
                if (sceneImages[i] != null && !sceneImages[i].isRecycled()) return true;
            }
            return false;
        }

        public Bitmap backdropFor(int sceneIdx, float sceneProgress) {
            int idx = Math.max(0, Math.min(MAX_SCENES - 1, sceneIdx));
            if (sceneClips[idx] != null) {
                Bitmap f = sceneClips[idx].sampleAt(sceneProgress);
                if (f != null && !f.isRecycled()) return f;
            }
            if (sceneImages[idx] != null && !sceneImages[idx].isRecycled()) {
                return sceneImages[idx];
            }
            // Only cycle across distinct populated clips/images when >= 2 unique assets exist;
            // never repeat a single fallback clip/sign endlessly across 5+ scenes.
            java.util.List<Integer> clipSlots = new java.util.ArrayList<>();
            for (int i = 0; i < MAX_SCENES; i++) {
                if (sceneClips[i] != null) clipSlots.add(i);
            }
            if (clipSlots.size() >= 2) {
                int slot = clipSlots.get(idx % clipSlots.size());
                Bitmap f = sceneClips[slot].sampleAt(sceneProgress);
                if (f != null && !f.isRecycled()) return f;
            }
            java.util.List<Bitmap> distinctImgs = new java.util.ArrayList<>();
            for (Bitmap b : sceneImages) {
                if (b != null && !b.isRecycled()) distinctImgs.add(b);
            }
            if (distinctImgs.size() >= 2) {
                return distinctImgs.get(idx % distinctImgs.size());
            }
            return null;
        }

        public void release() {
            for (int i = 0; i < MAX_SCENES; i++) {
                if (sceneClips[i] != null) {
                    sceneClips[i].close();
                    sceneClips[i] = null;
                }
                if (sceneImages[i] != null && !sceneImages[i].isRecycled()) {
                    try { sceneImages[i].recycle(); } catch (Exception ignored) {}
                    sceneImages[i] = null;
                }
            }
            for (File f : tempFiles) {
                try { if (f != null && f.exists()) f.delete(); } catch (Exception ignored) {}
            }
            tempFiles.clear();
        }
    }

    public interface StatusCallback {
        void onStage(String msg);
    }

    public static String normalizeProviderId(String raw) {
        if (raw == null) return "auto_cascade";
        String c = raw.trim().toLowerCase(Locale.US);
        if ("wikimedia_free".equals(c)) return "wikimedia_stock";
        if ("documentary".equals(c) || "nasa".equals(c) || "archive".equals(c) || "docu".equals(c)) return "documentary_free";
        if ("pexels_video".equals(c)) return "pexels_stock";
        if ("pixabay_video".equals(c)) return "pixabay_stock";
        if ("html5_motion".equals(c) || "shotcraft".equals(c)) return "html_motion";
        if ("three".equals(c) || "threejs".equals(c) || "three_3d".equals(c)
                || "threejs_3d".equals(c) || "threejs_hybrid".equals(c) || "3d_hybrid".equals(c)
                || "remotion_three".equals(c) || "remotion-three".equals(c) || "@remotion/three".equals(c)
                || "zach_3d".equals(c) || "animation_skills".equals(c)) return "threejs_3d";
        if ("google_flow_web".equals(c) || "flow_web".equals(c) || "labs_flow".equals(c)) return "google_flow";
        return c.isEmpty() ? "auto_cascade" : c;
    }

    private static boolean isDocumentaryTopic(StoryScript script) {
        if (script == null) return false;
        StringBuilder sb = new StringBuilder();
        if (script.title != null) sb.append(script.title).append(' ');
        if (script.scenes != null) {
            for (StoryScript.Scene sc : script.scenes) {
                if (sc.subtitle != null) sb.append(sc.subtitle).append(' ');
                if (sc.narration != null) sb.append(sc.narration).append(' ');
                if (sc.visualPrompt != null) sb.append(sc.visualPrompt).append(' ');
            }
        }
        String low = sb.toString().toLowerCase(Locale.US);
        String[] kws = {
            "documentary", "history of", "historical archive", "nasa", "planet mars",
            "deep space", "solar system", "wildlife documentary", "biography of",
            "discovery of", "ancient civilization", "real archival footage",
            "इतिहास", "डॉक्यूमेंट्री", "पृथ्वी का इतिहास"
        };
        for (String kw : kws) {
            if (low.contains(kw)) return true;
        }
        return false;
    }

    public static PreparedMedia prepareForRender(Context ctx, MediaPrefsAdapter prefs, StoryScript script, int width, int height, StatusCallback cb) {
        PreparedMedia media = new PreparedMedia();
        String chosen = normalizeProviderId(prefs.getVideoProvider());
        File cacheDir = new File(ctx.getCacheDir(), "video_providers");
        if (!cacheDir.exists()) cacheDir.mkdirs();

        boolean forceDocu = "documentary_free".equals(chosen)
                || ("auto_cascade".equals(chosen) && isDocumentaryTopic(script));
        if (forceDocu) {
            if (cb != null) cb.onStage("Fetching Free Documentary Footage (NASA + Wikimedia + Archive)...");
            boolean okDoc = fillDocumentaryClips(script, cacheDir, width, height, media);
            media.hasBackdrops = okDoc && media.hasAnyBackdrop();
            attachSceneStickers(prefs, script, media);
            media.providerUsed = "html_motion";
            media.providerLabel = media.hasBackdrops
                    ? labelFor("documentary_free")
                    : labelFor("html_motion");
            prefs.addLog("Video Engine active: " + media.providerLabel);
            return media;
        }

        if ("threejs_3d".equals(chosen)) {
            attachSceneStickers(prefs, script, media);
            media.providerUsed = "threejs_3d";
            media.providerLabel = labelFor("threejs_3d");
            if (cb != null) cb.onStage("Preparing Three.js 3D Hybrid + Remotion-Three Studio...");
            prefs.addLog("Video Engine active: " + media.providerLabel);
            return media;
        }
        boolean wantAiVideo = isAiAnimPrompt(script);
        boolean forceHtml = (script != null && script.customHtml != null && !script.customHtml.trim().isEmpty())
                || "html_motion".equals(chosen)
                || ("auto_cascade".equals(chosen) && !wantAiVideo);
        if (forceHtml) {
            attachSceneStickers(prefs, script, media);
            media.providerUsed = "html_motion";
            media.providerLabel = labelFor("html_motion");
            if (cb != null) cb.onStage("Preparing HTML5 + WAAPI Motion Studio...");
            prefs.addLog("Video Engine active: " + media.providerLabel);
            return media;
        }
        if ("auto2d_pro".equals(chosen) || "auto3d_pro".equals(chosen)) {
            media.providerUsed = "html_motion";
            media.providerLabel = labelFor("html_motion");
            return media;
        }
        boolean hasExternalVideoKey = !prefs.getFalKey().isEmpty()
                || !prefs.getReplicateKey().isEmpty()
                || !prefs.getPollinationsKey().isEmpty()
                || !prefs.getHfVideoToken().isEmpty()
                || !prefs.getNamedVideoKey("wireflow").isEmpty()
                || !prefs.getNamedVideoKey("kie").isEmpty()
                || !prefs.getNamedVideoKey("wavespeed").isEmpty()
                || !prefs.getNamedVideoKey("piapi").isEmpty()
                || !prefs.getNamedVideoKey("eachlabs").isEmpty()
                || !prefs.getNamedVideoKey("minimax").isEmpty()
                || !prefs.getNamedVideoKey("302ai").isEmpty()
                || !prefs.getNamedVideoKey("luma").isEmpty()
                || !prefs.getPexelsKey().isEmpty()
                || !prefs.getPixabayKey().isEmpty()
                || !prefs.getCustomVideoUrl().isEmpty()
                || prefs.hasGoogleFlowCookies()
                || hasConnectedVideoMcp(prefs);
        boolean forceZeroGpu = wantAiVideo;
        if ("auto_cascade".equals(chosen) && !hasExternalVideoKey && firstAiStudioKey(prefs).isEmpty() && !forceZeroGpu) {
            attachSceneStickers(prefs, script, media);
            media.providerUsed = "html_motion";
            media.providerLabel = labelFor("html_motion");
            if (cb != null) cb.onStage("Preparing Dynamic HTML5 Motion Graphics Studio...");
            prefs.addLog("Video Engine active: " + media.providerLabel);
            return media;
        }

        boolean hasAiStudioGemKey = !firstAiStudioKey(prefs).isEmpty();
        List<String> order = new ArrayList<>();
        if ("auto_cascade".equals(chosen)) {
            if (!prefs.getNamedVideoKey("wireflow").isEmpty()) order.add("wireflow_video");
            if (!prefs.getNamedVideoKey("kie").isEmpty()) order.add("kie_video");
            if (!prefs.getNamedVideoKey("wavespeed").isEmpty()) order.add("wavespeed_video");
            if (!prefs.getNamedVideoKey("piapi").isEmpty()) order.add("piapi_video");
            if (!prefs.getNamedVideoKey("eachlabs").isEmpty()) order.add("eachlabs_video");
            if (!prefs.getFalKey().isEmpty()) order.add("fal_video");
            if (hasConnectedVideoMcp(prefs)) order.add("mcp_video");
            if (!prefs.getHfVideoToken().isEmpty()) order.add("hf_video");
            if (!prefs.getPollinationsKey().isEmpty()) order.add("pollinations_video");
            if (!prefs.getNamedVideoKey("minimax").isEmpty()) order.add("minimax_video");
            if (!prefs.getNamedVideoKey("luma").isEmpty()) order.add("luma_video");
            if (!prefs.getReplicateKey().isEmpty()) order.add("replicate_video");
            if (!prefs.getNamedVideoKey("302ai").isEmpty()) order.add("302ai_video");
            if (hasAiStudioGemKey) order.add("gemini_veo");
            if (prefs.hasGoogleFlowCookies()) order.add("google_flow");
            if (hasAiStudioGemKey) order.add("gemini_imagen");
            if (!prefs.getPexelsKey().isEmpty()) order.add("pexels_stock");
            if (!prefs.getPixabayKey().isEmpty()) order.add("pixabay_stock");
            if (!prefs.getCustomVideoUrl().isEmpty()) order.add("custom_video_api");
            if (forceZeroGpu || !prefs.getHfVideoToken().isEmpty()) order.add("hf_zerogpu");
            // Never fall back to random archive.org/wikimedia stock or doorway hallucinations in auto_cascade;
            // exit cleanly so VideoRenderer2D renders jarvis_os_reel-grade HTML5 + WAAPI Motion Studio!
        } else {
            order.add(chosen);
        }

        for (String pid : order) {
            try {
                boolean ok = false;
                if ("pollinations_motion".equals(pid)) {
                    if (cb != null) cb.onStage("Generating studio AI visuals...");
                    ok = fillPollinationsImages(script, width, height, media);
                } else if ("wireflow_video".equals(pid) && !prefs.getNamedVideoKey("wireflow").isEmpty()) {
                    if (cb != null) cb.onStage("Running Wireflow Motion Graphics Workflow...");
                    ok = fillWireflowVideo(prefs, script, cacheDir, media);
                } else if (("kie_video".equals(pid) || "wavespeed_video".equals(pid)
                        || "piapi_video".equals(pid) || "eachlabs_video".equals(pid)
                        || "minimax_video".equals(pid) || "302ai_video".equals(pid)
                        || "luma_video".equals(pid))
                        && !prefs.getNamedVideoKey("302ai_video".equals(pid) ? "302ai" : pid.replace("_video", "")).isEmpty()) {
                    if (cb != null) cb.onStage("Generating AI Video (" + labelFor(pid) + ")...");
                    ok = fillAsyncRestVideo(pid, prefs, script, cacheDir, media);
                } else if ("fal_video".equals(pid) && !prefs.getFalKey().isEmpty()) {
                    if (cb != null) cb.onStage("Generating fal.ai AI Video (" + prefs.getFalVideoModel() + ")...");
                    ok = fillFalVideo(prefs, script, cacheDir, media);
                } else if ("replicate_video".equals(pid) && !prefs.getReplicateKey().isEmpty()) {
                    if (cb != null) cb.onStage("Generating Replicate AI Video (" + prefs.getReplicateVideoModel() + ")...");
                    ok = fillReplicateVideo(prefs, script, cacheDir, media);
                } else if ("pollinations_video".equals(pid) && !prefs.getPollinationsKey().isEmpty()) {
                    if (cb != null) cb.onStage("Generating Pollinations AI Video (" + prefs.getPollinationsVideoModel() + ")...");
                    ok = fillPollinationsVideo(prefs, script, cacheDir, media);
                } else if ("mcp_video".equals(pid) && hasConnectedVideoMcp(prefs)) {
                    if (cb != null) cb.onStage("Generating AI Video via signed-in Video MCP...");
                    ok = fillMcpVideo(prefs, script, cacheDir, media);
                } else if ("documentary_free".equals(pid)) {
                    if (cb != null) cb.onStage("Fetching Free Documentary Footage (NASA + Wiki + Archive)...");
                    ok = fillDocumentaryClips(script, cacheDir, width, height, media);
                } else if ("archive_stock".equals(pid)) {
                    if (cb != null) cb.onStage("Fetching public-domain HD B-roll clips...");
                    ok = fillArchiveClips(script, cacheDir, media);
                } else if ("gemini_imagen".equals(pid) && hasAiStudioGemKey) {
                    if (cb != null) cb.onStage("Generating 3D AI scene frames via Gemini Imagen...");
                    ok = fillGeminiImagenFrames(prefs, script, width, height, media);
                } else if ("wikimedia_stock".equals(pid)) {
                    if (cb != null) cb.onStage("Fetching HD stock backdrop media...");
                    ok = fillWikimediaImages(script, width, height, media);
                } else if ("pexels_stock".equals(pid) && !prefs.getPexelsKey().isEmpty()) {
                    if (cb != null) cb.onStage("Downloading Pexels HD video clips...");
                    ok = fillPexelsClips(prefs.getPexelsKey(), script, cacheDir, media);
                } else if ("pixabay_stock".equals(pid) && !prefs.getPixabayKey().isEmpty()) {
                    if (cb != null) cb.onStage("Downloading Pixabay HD video clips...");
                    ok = fillPixabayClips(prefs.getPixabayKey(), script, cacheDir, media);
                } else if ("hf_video".equals(pid) && !prefs.getHfVideoToken().isEmpty()) {
                    if (cb != null) cb.onStage("Generating HuggingFace AI Video (" + prefs.getHfVideoModel() + ")...");
                    ok = fillHuggingFaceVideo(prefs, script, cacheDir, media);
                } else if ("hf_zerogpu".equals(pid) || "hf_zerogpu_video".equals(pid) || "hfspace_video".equals(pid)) {
                    if (cb != null) cb.onStage("Generating Free HuggingFace ZeroGPU Video (LTX / CogVideoX)...");
                    ok = fillHfZeroGpuVideo(prefs, script, cacheDir, media);
                } else if ("gemini_veo".equals(pid) && hasAiStudioGemKey) {
                    if (cb != null) cb.onStage("Generating Google Veo AI Video...");
                    ok = fillGeminiVeoVideo(prefs, script, cacheDir, media);
                } else if ("google_flow".equals(pid)) {
                    if (cb != null) cb.onStage("Generating via Google Flow Web (labs.google)...");
                    ok = fillGoogleFlowVideo(prefs, script, cacheDir, media);
                } else if ("custom_video_api".equals(pid) && !prefs.getCustomVideoUrl().isEmpty()) {
                    if (cb != null) cb.onStage("Fetching video from Custom AI endpoint...");
                    ok = fillCustomVideoApi(prefs, script, cacheDir, media);
                }

                if (ok) {
                    media.hasBackdrops = media.hasAnyBackdrop();
                    attachSceneStickers(prefs, script, media);
                    media.providerUsed = "html_motion";
                    media.providerLabel = labelFor(pid);
                    prefs.addLog("Video Engine active: " + media.providerLabel);
                    return media;
                }
            } catch (Exception e) {
                prefs.addLog("Video Provider (" + pid + ") skipped: " + e.getMessage());
            }
        }

        attachSceneStickers(prefs, script, media);
        media.providerUsed = "html_motion";
        media.providerLabel = labelFor("html_motion");
        prefs.addLog("Video Engine: " + media.providerLabel + " active");
        return media;
    }

    private static boolean hasConnectedVideoMcp(MediaPrefsAdapter prefs) {
        for (String sid : new String[]{"fal", "heygen", "invideo", "varg", "ghostviral", "pictory", "replicate", "runway", "higgsfield", "apipod"}) {
            if (!prefs.getConnectedVideoMcpToken(sid).isEmpty()) return true;
        }
        return false;
    }

    private static String buildSceneVideoPrompt(StoryScript script, int idx) {
        StringBuilder sb = new StringBuilder();
        if (script != null && script.title != null && !script.title.trim().isEmpty()) {
            sb.append(script.title.trim()).append(". ");
        }
        if (script != null && script.scenes != null && idx >= 0 && idx < script.scenes.size()) {
            StoryScript.Scene sc = script.scenes.get(idx);
            String vp = sc.visualPrompt == null ? "" : sc.visualPrompt.trim();
            if (!vp.isEmpty()) sb.append(vp).append(". ");
            if (sc.subtitle != null && !sc.subtitle.trim().isEmpty()) sb.append(sc.subtitle.trim()).append(". ");
            if (vp.isEmpty() && sc.narration != null && !sc.narration.trim().isEmpty()) sb.append(sc.narration.trim());
        }
        String p = sanitizePrompt(sb.toString());
        if (p.isEmpty()) p = "dynamic cinematic shot";
        return p.length() > 320 ? p.substring(0, 320) : p + ", cinematic smooth motion";
    }

    private static String firstAiStudioKey(MediaPrefsAdapter prefs) {
        for (String k : prefs.getGeminiKeyPool()) {
            if (k != null && !k.isEmpty() && !k.startsWith("AQ.")) return k;
        }
        return "";
    }

    private static String labelFor(String pid) {
        if ("threejs_3d".equals(pid)) return "Three.js 3D Hybrid + Remotion-Three Studio";
        if ("html_motion".equals(pid)) return "HTML5 + WAAPI Motion Studio";
        if ("wireflow_video".equals(pid)) return "Wireflow.ai Motion Workflow";
        if ("kie_video".equals(pid)) return "Kie.ai AI Video (Veo/Kling)";
        if ("wavespeed_video".equals(pid)) return "WaveSpeed AI Video";
        if ("piapi_video".equals(pid)) return "PiAPI Kling/Hailuo Video";
        if ("eachlabs_video".equals(pid)) return "EachLabs AI Video";
        if ("minimax_video".equals(pid)) return "MiniMax Hailuo Video";
        if ("302ai_video".equals(pid)) return "302.AI Video Router";
        if ("luma_video".equals(pid)) return "Luma Dream Machine (Ray 2)";
        if ("fal_video".equals(pid)) return "fal.ai AI Video Engine";
        if ("replicate_video".equals(pid)) return "Replicate AI Video Engine";
        if ("pollinations_video".equals(pid)) return "Pollinations AI Video Engine";
        if ("mcp_video".equals(pid)) return "MCP OAuth AI Video Engine";
        if ("documentary_free".equals(pid)) return "Free Documentary (NASA + Wikimedia + Archive) + Motion HUD";
        if ("pollinations_motion".equals(pid)) return "Pollinations AI Studio Motion";
        if ("archive_stock".equals(pid)) return "Archive.org HD B-Roll";
        if ("gemini_imagen".equals(pid)) return "Gemini Imagen -> 3D Depth";
        if ("wikimedia_stock".equals(pid)) return "HD Stock -> 3D Camera";
        if ("pexels_stock".equals(pid)) return "Pexels HD Video";
        if ("pixabay_stock".equals(pid)) return "Pixabay HD Video";
        if ("hf_video".equals(pid)) return "HuggingFace AI Video";
        if ("hf_zerogpu".equals(pid) || "hf_zerogpu_video".equals(pid) || "hfspace_video".equals(pid)) return "HuggingFace ZeroGPU Free Video";
        if ("gemini_veo".equals(pid)) return "Google Veo AI Video";
        if ("google_flow".equals(pid)) return "Google Flow Web (labs.google)";
        if ("custom_video_api".equals(pid)) return "Custom AI Video API";
        return "JarvisOS Media GPU Engine";
    }

    private static boolean fillPollinationsImages(StoryScript script, int w, int h, PreparedMedia media) {
        int loaded = 0;
        String basePrompt = sanitizePrompt(script.title);
        int reqH = Math.min(1440, (int) Math.round(h * 1.14f));
        int count = Math.min(MAX_SCENES, script.scenes.size());
        for (int i = 0; i < count; i++) {
            StoryScript.Scene sc = script.scenes.get(i);
            String sceneHint = (sc.visualPrompt != null && !sc.visualPrompt.trim().isEmpty())
                ? sanitizePrompt(sc.visualPrompt)
                : sanitizePrompt(sc.subtitle + " " + sc.narration);
            String q = sceneHint.isEmpty() ? (basePrompt + ", dramatic studio shot") : sceneHint;
            if (!basePrompt.isEmpty() && !q.toLowerCase(Locale.US).contains(basePrompt.toLowerCase(Locale.US))) {
                q = basePrompt + ", " + q;
            }
            q += ", cinematic volumetric lighting, crisp editorial shot, rich dark contrast, zero text, zero watermark";
            if (q.length() > 220) q = q.substring(0, 220);
            try {
                Map<String, String> hdr = new HashMap<>();
                hdr.put("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36");
                String[] urls = new String[]{
                    "https://image.pollinations.ai/prompt/" + URLEncoder.encode(q, "UTF-8")
                        + "?width=" + w + "&height=" + reqH + "&model=flux&nologo=true&seed=" + (1000 + i * 77 + (int) (System.currentTimeMillis() % 999)),
                    "https://image.pollinations.ai/prompt/" + URLEncoder.encode(q, "UTF-8")
                        + "?width=" + w + "&height=" + reqH + "&model=turbo&nologo=true&seed=" + (500 + i * 31)
                };
                for (String url : urls) {
                    byte[] bytes = HttpJson.downloadBytes(url, hdr, 15000, 6_000_000);
                    if (bytes != null && bytes.length > 2048) {
                        Bitmap rawBmp = decodeScaledBitmap(bytes, w, reqH);
                        Bitmap cleanBmp = stripBottomWatermarkCrop(rawBmp);
                        if (cleanBmp != null) {
                            media.sceneImages[i] = cleanBmp;
                            loaded++;
                            break;
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        return loaded > 0;
    }

    private static Bitmap stripBottomWatermarkCrop(Bitmap src) {
        if (src == null || src.isRecycled()) return null;
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            int cropH = Math.max(64, (int) (h * 0.87f));
            if (cropH >= h) return src;
            Bitmap cropped = Bitmap.createBitmap(src, 0, 0, w, cropH);
            if (cropped != src) src.recycle();
            return cropped;
        } catch (Throwable ignored) {
            return src;
        }
    }

    private static boolean fillGeminiImagenFrames(MediaPrefsAdapter prefs, StoryScript script, int w, int h, PreparedMedia media) {
        String key = firstAiStudioKey(prefs);
        if (key.isEmpty()) return false;
        int loaded = 0;
        String aspectRatio = script.aspectMode == 0 ? "9:16" : "16:9";
        String basePrompt = sanitizePrompt(script.title);
        for (int i = 0; i < Math.min(MAX_SCENES, script.scenes.size()); i++) {
            StoryScript.Scene sc = script.scenes.get(i);
            String p = "Cinematic 3D Unreal Engine 5 film still, volumetric lighting, depth of field, no text: "
                + basePrompt + ", " + sanitizePrompt(sc.visualPrompt != null && !sc.visualPrompt.isEmpty() ? sc.visualPrompt : (sc.subtitle + " " + sc.narration));
            if (p.length() > 320) p = p.substring(0, 320);
            byte[] imgBytes = generateImagenSingleFrame(key, p, aspectRatio);
            if (imgBytes == null && i == 0) return false; // Fail fast if key lacks image quota
            if (imgBytes != null) {
                Bitmap bmp = decodeScaledBitmap(imgBytes, w, h);
                if (bmp != null) {
                    media.sceneImages[i] = bmp;
                    loaded++;
                }
            }
        }
        return loaded > 0;
    }

    private static byte[] generateImagenSingleFrame(String key, String prompt, String aspectRatio) {
        try {
            String url = "https://generativelanguage.googleapis.com/v1beta/models/imagen-3.0-generate-002:predict?key="
                + URLEncoder.encode(key, "UTF-8");
            JSONObject body = new JSONObject()
                .put("instances", new JSONArray().put(new JSONObject().put("prompt", prompt)))
                .put("parameters", new JSONObject().put("sampleCount", 1).put("aspectRatio", aspectRatio));
            HttpJson.Resp r = HttpJson.postJson(url, null, body.toString(), 14000);
            if (r.ok && r.body != null) {
                JSONObject j = new JSONObject(r.body);
                JSONArray preds = j.optJSONArray("predictions");
                if (preds != null && preds.length() > 0) {
                    String b64 = preds.getJSONObject(0).optString("bytesBase64Encoded", "");
                    if (!b64.isEmpty()) return android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String extractSceneKeywords(StoryScript script, int sceneIdx) {
        String raw = "";
        if (script != null && sceneIdx >= 0 && sceneIdx < script.scenes.size()) {
            StoryScript.Scene sc = script.scenes.get(sceneIdx);
            if (sc.visualPrompt != null && !sc.visualPrompt.trim().isEmpty()) {
                raw = sc.visualPrompt;
            } else {
                raw = (sc.subtitle != null ? sc.subtitle : "") + " " + (sc.narration != null ? sc.narration : "");
            }
        }
        if (script != null && raw.trim().isEmpty()) raw = script.title;
        String low = sanitizePrompt(raw).toLowerCase(Locale.US);
        String mapped = low
                .replaceAll("\\b(paisa|paise|rupay|income|kamai|earning|finance)\\b", "cash money growth")
                .replaceAll("\\b(mobile|phone|app|apk|android)\\b", "smartphone technology app")
                .replaceAll("\\b(ai|jarvis|robot|coding|code|dev)\\b", "futuristic ai holographic")
                .replaceAll("\\b(duniya|world|city|shehar|space)\\b", "futuristic city skyline")
                .replaceAll("\\b(success|growth|business|launch|startup)\\b", "modern startup office")
                .replaceAll("[^a-z0-9\\s]", " ")
                .replaceAll("\\b(hai|hain|ka|ki|ke|ko|se|mein|par|kya|aur|bhai|yeh|woh|toh|bhi|ab|hi|nahi|nahin|kar|karo|raha|rhi|the|and|for|with|from|this|that|your|into|only)\\b", " ")
                .replaceAll("\\s+", " ")
                .trim();
        String[] words = mapped.split("\\s+");
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (String w : words) {
            if (w.length() < 3) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(w);
            if (++count >= 4) break;
        }
        String res = sb.toString().trim();
        if (!res.isEmpty()) return res;
        String base = sanitizePrompt(script != null ? script.title : "").replaceAll("[^a-zA-Z0-9\\s]", " ").replaceAll("\\s+", " ").trim();
        return base.isEmpty() ? "futuristic technology neon city" : base;
    }

    private static boolean fillWikimediaImages(StoryScript script, int w, int h, PreparedMedia media) {
        int loaded = 0;
        int target = Math.min(MAX_SCENES, Math.max(4, script.scenes.size()));
        String orient = w < h ? "portrait" : "landscape";
        java.util.Set<String> seenUrls = new java.util.HashSet<>();
        for (int i = 0; i < target; i++) {
            String topic = extractSceneKeywords(script, i);
            JSONArray items = searchMediaPreviewJson("wikimedia_stock", topic, orient, 4);
            for (int j = 0; j < items.length(); j++) {
                String url = items.optJSONObject(j).optString("url", "");
                if (url.isEmpty() || seenUrls.contains(url)) continue;
                byte[] bytes = HttpJson.downloadBytes(url, null, 15000, 6_000_000);
                if (bytes != null) {
                    Bitmap bmp = decodeScaledBitmap(bytes, w, h);
                    if (bmp != null) {
                        seenUrls.add(url);
                        media.sceneImages[i] = bmp;
                        loaded++;
                        break;
                    }
                }
            }
        }
        return loaded > 0;
    }

    private static boolean fillPexelsClips(String key, StoryScript script, File cacheDir, PreparedMedia media) {
        int target = Math.min(MAX_SCENES, Math.max(4, script.scenes.size()));
        String orient = script.aspectMode == 0 ? "portrait" : "landscape";
        JSONArray picked = new JSONArray();
        java.util.Set<String> seenUrls = new java.util.HashSet<>();
        for (int i = 0; i < target; i++) {
            String kw = extractSceneKeywords(script, i);
            JSONArray hits = searchPexels(key, kw, orient, 3);
            for (int j = 0; j < hits.length(); j++) {
                JSONObject o = hits.optJSONObject(j);
                String u = o != null ? o.optString("url", "") : "";
                if (!u.isEmpty() && !seenUrls.contains(u)) {
                    seenUrls.add(u);
                    picked.put(o);
                    break;
                }
            }
        }
        if (picked.length() == 0) {
            picked = searchPexels(key, extractSceneKeywords(script, 0), orient, 4);
        }
        return downloadVideoClipsToSamplers(picked, cacheDir, "px", media);
    }

    private static boolean fillPixabayClips(String key, StoryScript script, File cacheDir, PreparedMedia media) {
        int target = Math.min(MAX_SCENES, Math.max(4, script.scenes.size()));
        JSONArray picked = new JSONArray();
        java.util.Set<String> seenUrls = new java.util.HashSet<>();
        for (int i = 0; i < target; i++) {
            String kw = extractSceneKeywords(script, i);
            JSONArray hits = searchPixabay(key, kw, 3);
            for (int j = 0; j < hits.length(); j++) {
                JSONObject o = hits.optJSONObject(j);
                String u = o != null ? o.optString("url", "") : "";
                if (!u.isEmpty() && !seenUrls.contains(u)) {
                    seenUrls.add(u);
                    picked.put(o);
                    break;
                }
            }
        }
        if (picked.length() == 0) {
            picked = searchPixabay(key, extractSceneKeywords(script, 0), 4);
        }
        return downloadVideoClipsToSamplers(picked, cacheDir, "pb", media);
    }

    private static boolean fillArchiveClips(StoryScript script, File cacheDir, PreparedMedia media) {
        try {
            String topic = sanitizePrompt(script.title);
            if (topic.isEmpty()) topic = "futuristic neon space city";
            String qUrl = "https://archive.org/advancedsearch.php?q="
                + URLEncoder.encode("mediatype:movies AND (" + topic + ")", "UTF-8")
                + "&fl[]=identifier&fl[]=title&rows=6&page=1&output=json";
            HttpJson.Resp r = HttpJson.get(qUrl, null, 12000);
            if (!r.ok || r.body == null) return false;
            JSONArray docs = new JSONObject(r.body).optJSONObject("response") != null
                ? new JSONObject(r.body).getJSONObject("response").optJSONArray("docs") : null;
            if (docs == null || docs.length() == 0) {
                r = HttpJson.get("https://archive.org/advancedsearch.php?q=mediatype:movies%20AND%20abstract&fl[]=identifier&rows=6&output=json", null, 12000);
                docs = (r.ok && r.body != null && new JSONObject(r.body).optJSONObject("response") != null)
                    ? new JSONObject(r.body).getJSONObject("response").optJSONArray("docs") : null;
            }
            if (docs == null) return false;
            JSONArray mp4Urls = new JSONArray();
            for (int i = 0; i < docs.length() && mp4Urls.length() < 4; i++) {
                String ident = docs.getJSONObject(i).optString("identifier", "");
                if (ident.isEmpty()) continue;
                HttpJson.Resp mr = HttpJson.get("https://archive.org/metadata/" + URLEncoder.encode(ident, "UTF-8") + "/files", null, 10000);
                if (!mr.ok || mr.body == null) continue;
                JSONArray files = new JSONObject(mr.body).optJSONArray("result");
                if (files == null) continue;
                for (int f = 0; f < files.length(); f++) {
                    JSONObject fo = files.getJSONObject(f);
                    String name = fo.optString("name", "");
                    long sz = 0L;
                    try { sz = Long.parseLong(fo.optString("size", "0")); } catch (Exception ignored) {}
                    if (name.toLowerCase(Locale.US).endsWith(".mp4") && sz > 50_000L && sz < 16_000_000L) {
                        mp4Urls.put(new JSONObject().put("url", "https://archive.org/download/" + ident + "/" + URLEncoder.encode(name, "UTF-8").replace("+", "%20")));
                        break;
                    }
                }
            }
            return downloadVideoClipsToSamplers(mp4Urls, cacheDir, "ia", media);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean downloadVideoClipsToSamplers(JSONArray items, File cacheDir, String prefix, PreparedMedia media) {
        int loaded = 0;
        Map<String, String> hdr = new HashMap<>();
        hdr.put("User-Agent", "JarvisOS/8.0 (Documentary Engine)");
        for (int i = 0; i < Math.min(MAX_SCENES, items.length()); i++) {
            if (media.sceneClips[i] != null) continue;
            String url = items.optJSONObject(i).optString("url", "");
            if (url.isEmpty()) continue;
            String ext = url.toLowerCase(Locale.US).contains(".webm") ? ".webm" : ".mp4";
            File out = new File(cacheDir, prefix + "_" + System.currentTimeMillis() + "_" + i + ext);
            if (HttpJson.downloadToFile(url, hdr, out, 28000)) {
                media.tempFiles.add(out);
                ClipSampler cs = new ClipSampler(out);
                if (cs.sampleAt(0.1f) != null) {
                    media.sceneClips[i] = cs;
                    loaded++;
                } else {
                    cs.close();
                }
            }
        }
        return loaded > 0;
    }

    /**
     * Fetches authentic Documentary / Science / History B-Roll from 3 Zero-Key Public APIs:
     * 1) NASA Video Library (images-api.nasa.gov)
     * 2) Wikimedia Commons Video API (commons.wikimedia.org)
     * 3) Internet Archive Movies (archive.org) + Wikimedia Archival Stills fallback
     */
    private static boolean fillDocumentaryClips(StoryScript script, File cacheDir, int w, int h, PreparedMedia media) {
        JSONArray pool = new JSONArray();
        String baseKw = sanitizePrompt(script.title);
        if (baseKw.isEmpty()) baseKw = "earth space history science";
        JSONArray nasa = searchNasaVideos(baseKw, 3);
        for (int i = 0; i < nasa.length(); i++) pool.put(nasa.optJSONObject(i));
        JSONArray wikiV = searchWikimediaVideos(baseKw, 3);
        for (int i = 0; i < wikiV.length(); i++) pool.put(wikiV.optJSONObject(i));
        boolean gotClips = pool.length() > 0 && downloadVideoClipsToSamplers(pool, cacheDir, "docu", media);
        if (!gotClips) {
            gotClips = fillArchiveClips(script, cacheDir, media);
        }
        boolean gotImgs = fillWikimediaImages(script, w, h, media);
        return gotClips || gotImgs;
    }

    public static JSONArray searchNasaVideos(String query, int limit) {
        JSONArray arr = new JSONArray();
        try {
            String q = sanitizePrompt(query);
            if (q.isEmpty()) q = "earth space rocket";
            String u = "https://images-api.nasa.gov/search?q=" + URLEncoder.encode(q, "UTF-8") + "&media_type=video&page_size=" + (limit * 2);
            HttpJson.Resp r = HttpJson.get(u, null, 10000);
            if (!r.ok || r.body == null) return arr;
            JSONObject col = new JSONObject(r.body).optJSONObject("collection");
            JSONArray items = col != null ? col.optJSONArray("items") : null;
            if (items == null) return arr;
            for (int i = 0; i < items.length() && arr.length() < limit; i++) {
                JSONObject it = items.getJSONObject(i);
                String manifestUrl = it.optString("href", "");
                if (manifestUrl.isEmpty()) continue;
                HttpJson.Resp mr = HttpJson.get(manifestUrl, null, 8000);
                if (!mr.ok || mr.body == null) continue;
                JSONArray mArr = new JSONArray(mr.body);
                String mp4 = "";
                for (int j = 0; j < mArr.length(); j++) {
                    String s = mArr.optString(j, "");
                    if (s.endsWith("~mobile.mp4") || s.endsWith("~small.mp4") || s.endsWith("~medium.mp4")) {
                        mp4 = s.replace("http://", "https://");
                        break;
                    }
                    if (mp4.isEmpty() && s.endsWith(".mp4")) mp4 = s.replace("http://", "https://");
                }
                if (!mp4.isEmpty()) {
                    JSONArray data = it.optJSONArray("data");
                    String title = (data != null && data.length() > 0) ? data.getJSONObject(0).optString("title", "NASA Clip") : "NASA Clip";
                    arr.put(new JSONObject().put("title", title).put("url", mp4).put("type", "video"));
                }
            }
        } catch (Exception ignored) {}
        return arr;
    }

    public static JSONArray searchWikimediaVideos(String query, int limit) {
        JSONArray arr = new JSONArray();
        try {
            String q = sanitizePrompt(query);
            if (q.isEmpty()) q = "history city technology";
            String url = "https://commons.wikimedia.org/w/api.php?action=query&generator=search&gsrsearch="
                    + URLEncoder.encode(q + " filetype:video", "UTF-8")
                    + "&gsrnamespace=6&gsrlimit=" + (limit * 3)
                    + "&prop=imageinfo&iiprop=url|mime|size&format=json";
            Map<String, String> h = new HashMap<>();
            h.put("User-Agent", "JarvisOS/8.0 (Documentary Engine)");
            HttpJson.Resp r = HttpJson.get(url, h, 11000);
            if (!r.ok || r.body == null) return arr;
            JSONObject qry = new JSONObject(r.body).optJSONObject("query");
            JSONObject pages = qry != null ? qry.optJSONObject("pages") : null;
            if (pages == null) return arr;
            java.util.Iterator<String> keys = pages.keys();
            while (keys.hasNext() && arr.length() < limit) {
                JSONObject pg = pages.getJSONObject(keys.next());
                JSONArray ii = pg.optJSONArray("imageinfo");
                if (ii == null || ii.length() == 0) continue;
                JSONObject info = ii.getJSONObject(0);
                String mime = info.optString("mime", "");
                long sz = info.optLong("size", 0);
                String u = info.optString("url", "");
                if (!u.isEmpty() && (mime.startsWith("video/") || u.endsWith(".mp4") || u.endsWith(".webm")) && sz > 20_000 && sz < 22_000_000) {
                    arr.put(new JSONObject().put("title", pg.optString("title", "").replace("File:", "")).put("url", u).put("type", "video"));
                }
            }
        } catch (Exception ignored) {}
        return arr;
    }

    public static JSONArray searchGifsAndStickers(String klipyKey, String giphyKey, String query, int limit) {
        JSONArray arr = new JSONArray();
        String q = sanitizePrompt(query);
        if (q.isEmpty()) q = "reaction celebration arrow";
        try {
            if (klipyKey != null && !klipyKey.trim().isEmpty()) {
                String u = "https://api.klipy.com/api/v1/" + URLEncoder.encode(klipyKey.trim(), "UTF-8")
                        + "/gifs/search?q=" + URLEncoder.encode(q, "UTF-8") + "&per_page=" + limit;
                HttpJson.Resp r = HttpJson.get(u, null, 8000);
                if (r.ok && r.body != null) {
                    JSONObject root = new JSONObject(r.body);
                    JSONArray data = root.optJSONObject("data") != null ? root.getJSONObject("data").optJSONArray("data") : root.optJSONArray("data");
                    if (data != null) {
                        for (int i = 0; i < data.length() && arr.length() < limit; i++) {
                            JSONObject item = data.getJSONObject(i);
                            JSONObject file = item.optJSONObject("file");
                            JSONObject sm = file != null ? (file.optJSONObject("sm") != null ? file.optJSONObject("sm") : file.optJSONObject("xs")) : null;
                            JSONObject gifObj = sm != null ? sm.optJSONObject("gif") : null;
                            String url = gifObj != null ? gifObj.optString("url", "") : item.optString("url", "");
                            if (!url.isEmpty()) arr.put(new JSONObject().put("title", item.optString("title", "Klipy Sticker")).put("url", url).put("type", "gif"));
                        }
                    }
                }
            }
            if (arr.length() < limit && giphyKey != null && !giphyKey.trim().isEmpty()) {
                String u = "https://api.giphy.com/v1/stickers/search?api_key=" + URLEncoder.encode(giphyKey.trim(), "UTF-8")
                        + "&q=" + URLEncoder.encode(q, "UTF-8") + "&limit=" + limit + "&rating=g";
                HttpJson.Resp r = HttpJson.get(u, null, 8000);
                if (r.ok && r.body != null) {
                    JSONArray data = new JSONObject(r.body).optJSONArray("data");
                    if (data != null) {
                        for (int i = 0; i < data.length() && arr.length() < limit; i++) {
                            JSONObject imgs = data.getJSONObject(i).optJSONObject("images");
                            JSONObject fw = imgs != null ? (imgs.optJSONObject("fixed_width_small") != null ? imgs.optJSONObject("fixed_width_small") : imgs.optJSONObject("fixed_width")) : null;
                            String url = fw != null ? fw.optString("url", "") : "";
                            if (!url.isEmpty()) arr.put(new JSONObject().put("title", data.getJSONObject(i).optString("title", "Giphy Sticker")).put("url", url).put("type", "gif"));
                        }
                    }
                }
            }
            if (arr.length() == 0) {
                String wm = "https://commons.wikimedia.org/w/api.php?action=query&generator=search&gsrsearch="
                        + URLEncoder.encode(q + " filemime:image/gif", "UTF-8")
                        + "&gsrnamespace=6&gsrlimit=" + (limit * 2)
                        + "&prop=imageinfo&iiprop=url|mime|size&format=json";
                Map<String, String> h = new HashMap<>();
                h.put("User-Agent", "JarvisOS/8.0 (GIF Search)");
                HttpJson.Resp r = HttpJson.get(wm, h, 8000);
                if (r.ok && r.body != null) {
                    JSONObject qry = new JSONObject(r.body).optJSONObject("query");
                    JSONObject pages = qry != null ? qry.optJSONObject("pages") : null;
                    if (pages != null) {
                        java.util.Iterator<String> keys = pages.keys();
                        while (keys.hasNext() && arr.length() < limit) {
                            JSONObject pg = pages.getJSONObject(keys.next());
                            JSONArray ii = pg.optJSONArray("imageinfo");
                            if (ii == null || ii.length() == 0) continue;
                            JSONObject info = ii.getJSONObject(0);
                            long sz = info.optLong("size", 0);
                            String url = info.optString("url", "");
                            if (!url.isEmpty() && "image/gif".equals(info.optString("mime")) && sz > 2000 && sz < 450_000) {
                                arr.put(new JSONObject().put("title", pg.optString("title", "").replace("File:", "")).put("url", url).put("type", "gif"));
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return arr;
    }

    private static void attachSceneStickers(MediaPrefsAdapter prefs, StoryScript script, PreparedMedia media) {
        try {
            if (script == null || script.scenes == null) return;
            String kKey = prefs != null ? prefs.getKlipyKey() : "";
            String gKey = prefs != null ? prefs.getGiphyKey() : "";
            String low = ((script.title == null ? "" : script.title) + " " + (script.scenes.isEmpty() ? "" : script.scenes.get(0).narration)).toLowerCase(Locale.US);
            boolean wantsGif = !kKey.isEmpty() || !gKey.isEmpty() || low.contains("gif") || low.contains("sticker") || low.contains("meme");
            if (!wantsGif) return;
            String kw = extractSceneKeywords(script, 0);
            JSONArray found = searchGifsAndStickers(kKey, gKey, kw, Math.min(3, script.scenes.size()));
            Map<String, String> h = new HashMap<>();
            h.put("User-Agent", "JarvisOS/8.0");
            for (int i = 0; i < Math.min(MAX_SCENES, found.length()); i++) {
                String u = found.optJSONObject(i).optString("url", "");
                if (u.isEmpty()) continue;
                byte[] b = HttpJson.downloadBytes(u, h, 7000, 480_000);
                if (b != null && b.length > 512) {
                    media.sceneStickerUrls[i] = "data:image/gif;base64," + android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static boolean attachClipUrlToScene(String videoUrl, Map<String, String> headers, File cacheDir, String prefix, PreparedMedia media, int sceneIdx) {
        if (videoUrl == null || videoUrl.isEmpty()) return false;
        File out = new File(cacheDir, prefix + "_" + System.currentTimeMillis() + ".mp4");
        if (HttpJson.downloadToFile(videoUrl, headers, out, 40000)) {
            media.tempFiles.add(out);
            ClipSampler cs = new ClipSampler(out);
            if (cs.sampleAt(0.1f) != null) {
                media.sceneClips[Math.max(0, Math.min(MAX_SCENES - 1, sceneIdx))] = cs;
                return true;
            }
            cs.close();
        }
        return false;
    }

    private static boolean fillFalVideo(MediaPrefsAdapter prefs, StoryScript script, File cacheDir, PreparedMedia media) {
        try {
            String key = prefs.getFalKey();
            if (key.isEmpty()) return false;
            String model = prefs.getFalVideoModel().replaceAll("^/+", "");
            Map<String, String> h = new HashMap<>();
            h.put("Authorization", "Key " + key);
            h.put("User-Agent", "JarvisOS/8.3");
            int count = Math.min(3, Math.max(1, script != null && script.scenes != null ? script.scenes.size() : 1));
            int attached = 0;
            for (int si = 0; si < count; si++) {
                String prompt = buildSceneVideoPrompt(script, si);
                JSONObject body = new JSONObject()
                        .put("prompt", prompt)
                        .put("aspect_ratio", script.aspectMode == 0 ? "9:16" : "16:9");
                HttpJson.Resp r = HttpJson.postJson("https://queue.fal.run/" + model, h, body.toString(), 25000);
                if (!r.ok || r.body == null) {
                    if (si == 0) return false;
                    break;
                }
                JSONObject q = new JSONObject(r.body);
                String statusUrl = q.optString("status_url", "");
                String respUrl = q.optString("response_url", "");
                if (respUrl.isEmpty()) {
                    if (attachClipUrlToScene(extractFirstVideoUrl(r.body), null, cacheDir, "fal_s" + si, media, si)) attached++;
                    continue;
                }
                for (int poll = 0; poll < 24; poll++) {
                    Thread.sleep(3000);
                    HttpJson.Resp sr = HttpJson.get(statusUrl.isEmpty() ? respUrl : statusUrl, h, 15000);
                    if (!sr.ok || sr.body == null) continue;
                    String st = new JSONObject(sr.body).optString("status", "").toUpperCase(Locale.US);
                    if ("COMPLETED".equals(st) || statusUrl.isEmpty()) {
                        HttpJson.Resp rr = HttpJson.get(respUrl, h, 20000);
                        if (rr.ok && rr.body != null && attachClipUrlToScene(extractFirstVideoUrl(rr.body), null, cacheDir, "fal_s" + si, media, si)) {
                            attached++;
                        }
                        break;
                    }
                    if ("FAILED".equals(st) || "ERROR".equals(st) || "CANCELLED".equals(st)) break;
                }
            }
            return attached > 0;
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean fillReplicateVideo(MediaPrefsAdapter prefs, StoryScript script, File cacheDir, PreparedMedia media) {
        try {
            String key = prefs.getReplicateKey();
            if (key.isEmpty()) return false;
            String model = prefs.getReplicateVideoModel().replaceAll("^/+|/+$", "");
            Map<String, String> h = new HashMap<>();
            h.put("Authorization", "Bearer " + key);
            h.put("Prefer", "wait=60");
            h.put("Cancel-After", "4m");
            h.put("User-Agent", "JarvisOS/8.3");
            int count = Math.min(3, Math.max(1, script != null && script.scenes != null ? script.scenes.size() : 1));
            int attached = 0;
            for (int si = 0; si < count; si++) {
                String prompt = buildSceneVideoPrompt(script, si);
                JSONObject body = new JSONObject().put("input", new JSONObject()
                        .put("prompt", prompt)
                        .put("aspect_ratio", script.aspectMode == 0 ? "9:16" : "16:9"));
                HttpJson.Resp r = HttpJson.postJson("https://api.replicate.com/v1/models/" + model + "/predictions", h, body.toString(), 68000);
                if (!r.ok || r.body == null) {
                    if (si == 0) return false;
                    break;
                }
                JSONObject pj = new JSONObject(r.body);
                for (int poll = 0; poll < 20; poll++) {
                    String st = pj.optString("status", "").toLowerCase(Locale.US);
                    if ("succeeded".equals(st)) {
                        if (attachClipUrlToScene(extractFirstVideoUrl(pj.toString()), null, cacheDir, "rep_s" + si, media, si)) attached++;
                        break;
                    }
                    if ("failed".equals(st) || "canceled".equals(st) || "error".equals(st)) break;
                    JSONObject urls = pj.optJSONObject("urls");
                    String getUrl = urls != null ? urls.optString("get", "") : "";
                    if (getUrl.isEmpty()) break;
                    Thread.sleep(3000);
                    Map<String, String> gh = new HashMap<>();
                    gh.put("Authorization", "Bearer " + key);
                    HttpJson.Resp pr = HttpJson.get(getUrl, gh, 15000);
                    if (pr.ok && pr.body != null) pj = new JSONObject(pr.body);
                }
            }
            return attached > 0;
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean fillPollinationsVideo(MediaPrefsAdapter prefs, StoryScript script, File cacheDir, PreparedMedia media) {
        try {
            String key = prefs.getPollinationsKey();
            if (key.isEmpty()) return false;
            String model = prefs.getPollinationsVideoModel();
            String prompt = buildSceneVideoPrompt(script, 0);
            String ar = script.aspectMode == 0 ? "9:16" : "16:9";
            String u = "https://gen.pollinations.ai/video/" + URLEncoder.encode(prompt, "UTF-8")
                    + "?model=" + URLEncoder.encode(model, "UTF-8")
                    + "&aspectRatio=" + URLEncoder.encode(ar, "UTF-8")
                    + "&duration=5";
            Map<String, String> h = new HashMap<>();
            h.put("Authorization", "Bearer " + key);
            h.put("User-Agent", "JarvisOS/8.3");
            return attachClipUrlToScene(u, h, cacheDir, "pollvid", media, 0);
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean fillMcpVideo(MediaPrefsAdapter prefs, StoryScript script, File cacheDir, PreparedMedia media) {
        String[][] servers = {
            {"fal", "https://mcp.fal.ai/mcp-relay"},
            {"heygen", "https://mcp.heygen.com/mcp/v1"},
            {"invideo", "https://mcp.invideo.io/mcp"},
            {"varg", "https://mcp.varg.ai/mcp"},
            {"ghostviral", "https://ghostviralai.com/mcp"},
            {"pictory", "https://mcp.pictory.ai/mcp"},
            {"replicate", "https://mcp.replicate.com/mcp"},
            {"runway", "https://mcp.runwayml.com/mcp"},
            {"higgsfield", "https://mcp.higgsfield.ai/mcp"},
            {"apipod", "https://api.apipod.ai/mcp"}
        };
        int count = Math.min(2, Math.max(1, script != null && script.scenes != null ? script.scenes.size() : 1));
        for (String[] srv : servers) {
            String sid = srv[0], ep = srv[1];
            String tok = prefs.getConnectedVideoMcpToken(sid);
            if (tok.isEmpty()) continue;
            try {
                boolean isStrict = "heygen".equals(sid) || "invideo".equals(sid) || "varg".equals(sid) || "ghostviral".equals(sid) || "pictory".equals(sid);
                Map<String, String> h = new HashMap<>();
                h.put("Authorization", "Bearer " + tok);
                h.put("Accept", "application/json, text/event-stream");
                h.put("User-Agent", isStrict ? "GeminiCLI/1.0" : "JarvisOS/8.3.8");
                if (isStrict) {
                    try {
                        String initBody = new JSONObject().put("jsonrpc", "2.0").put("id", 0).put("method", "initialize")
                                .put("params", new JSONObject().put("protocolVersion", "2024-11-05")
                                        .put("capabilities", new JSONObject())
                                        .put("clientInfo", new JSONObject().put("name", "gemini-cli").put("version", "1.0.0"))).toString();
                        HttpJson.Resp ir = HttpJson.postJson(ep, h, initBody, 10000);
                        String sidHdr = ir != null ? ir.mcpSessionId : "";
                        if (sidHdr != null && !sidHdr.trim().isEmpty()) h.put("Mcp-Session-Id", sidHdr.trim());
                        HttpJson.postJson(ep, h, new JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized").toString(), 6000);
                    } catch (Exception ignored) {}
                }
                String listBody = new JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/list").put("params", new JSONObject()).toString();
                HttpJson.Resp lr = HttpJson.postJson(ep, h, listBody, 12000);
                if (!lr.ok || lr.body == null) continue;
                String rawL = lr.body.trim();
                if (rawL.contains("data:")) {
                    for (String ln : rawL.split("\n")) {
                        if (ln.trim().startsWith("data:") && ln.contains("{")) { rawL = ln.trim().substring(5).trim(); break; }
                    }
                }
                JSONObject resObj = new JSONObject(rawL).optJSONObject("result");
                JSONArray tools = resObj != null ? resObj.optJSONArray("tools") : null;
                if (tools == null) continue;
                String picked = "";
                JSONObject pickedProps = new JSONObject();
                for (int i = 0; i < tools.length(); i++) {
                    JSONObject tj = tools.getJSONObject(i);
                    String tn = tj.optString("name", "");
                    String low = tn.toLowerCase(Locale.US);
                    if (low.contains("generate_video") || low.contains("text_to_video") || low.contains("avatar_video") || low.contains("video") || low.contains("create_prediction")) {
                        picked = tn;
                        JSONObject is = tj.optJSONObject("inputSchema");
                        if (is != null && is.optJSONObject("properties") != null) pickedProps = is.optJSONObject("properties");
                        break;
                    }
                }
                if (picked.isEmpty()) continue;
                int attached = 0;
                for (int si = 0; si < count; si++) {
                    String prompt = buildSceneVideoPrompt(script, si);
                    JSONObject callArgs = new JSONObject();
                    if (pickedProps.has("script")) callArgs.put("script", prompt);
                    else if (pickedProps.has("input_text")) callArgs.put("input_text", prompt);
                    else callArgs.put("prompt", prompt);
                    if (pickedProps.has("aspect_ratio")) callArgs.put("aspect_ratio", script.aspectMode == 0 ? "9:16" : "16:9");
                    if (pickedProps.has("ratio")) callArgs.put("ratio", script.aspectMode == 0 ? "9:16" : "16:9");
                    if ("fal".equals(sid) && (pickedProps.has("model") || pickedProps.length() == 0)) callArgs.put("model", prefs.getFalVideoModel());
                    String callBody = new JSONObject().put("jsonrpc", "2.0").put("id", 2 + si).put("method", "tools/call")
                            .put("params", new JSONObject().put("name", picked).put("arguments", callArgs)).toString();
                    HttpJson.Resp cr = HttpJson.postJson(ep, h, callBody, 75000);
                    if (cr.ok && cr.body != null) {
                        String vidU = extractFirstVideoUrl(cr.body);
                        if (attachClipUrlToScene(vidU, null, cacheDir, "mcpvid_" + sid + "_s" + si, media, si)) attached++;
                    }
                }
                if (attached > 0) return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    private static boolean fillHuggingFaceVideo(MediaPrefsAdapter prefs, StoryScript script, File cacheDir, PreparedMedia media) {
        try {
            String model = prefs.getHfVideoModel();
            String url = "https://router.huggingface.co/hf-inference/models/" + model;
            Map<String, String> h = new HashMap<>();
            h.put("Authorization", "Bearer " + prefs.getHfVideoToken());
            String prompt = buildSceneVideoPrompt(script, 0);
            byte[] mp4Bytes = downloadPostBinary(url, h, new JSONObject().put("inputs", prompt).toString(), 60000);
            if (mp4Bytes != null && mp4Bytes.length > 64) {
                if (mp4Bytes[0] == '{') {
                    String vidU = extractFirstVideoUrl(new String(mp4Bytes, java.nio.charset.StandardCharsets.UTF_8));
                    if (attachClipUrlToScene(vidU, null, cacheDir, "hf", media, 0)) return true;
                } else if (mp4Bytes.length > 8192) {
                    File out = new File(cacheDir, "hf_" + System.currentTimeMillis() + ".mp4");
                    try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                        fos.write(mp4Bytes);
                    }
                    media.tempFiles.add(out);
                    ClipSampler cs = new ClipSampler(out);
                    if (cs.sampleAt(0.1f) != null) {
                        media.sceneClips[0] = cs;
                        return true;
                    }
                    cs.close();
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean fillGeminiVeoVideo(MediaPrefsAdapter prefs, StoryScript script, File cacheDir, PreparedMedia media) {
        try {
            String key = firstAiStudioKey(prefs);
            if (key.isEmpty()) return false;
            String veoModel = prefs.getVeoModel();
            String prompt = sanitizePrompt(script.title + ". " + (script.scenes.isEmpty() ? "" : script.scenes.get(0).subtitle));
            JSONObject body = new JSONObject()
                .put("instances", new JSONArray().put(new JSONObject().put("prompt", prompt)))
                .put("parameters", new JSONObject()
                    .put("aspectRatio", script.aspectMode == 0 ? "9:16" : "16:9")
                    .put("durationSeconds", 5));
            String startUrl = "https://generativelanguage.googleapis.com/v1beta/models/" + veoModel
                + ":predictLongRunning?key=" + URLEncoder.encode(key, "UTF-8");
            HttpJson.Resp r = HttpJson.postJson(startUrl, null, body.toString(), 25000);
            if (!r.ok || r.body == null) return false;

            String opName = new JSONObject(r.body).optString("name", "");
            if (opName.isEmpty()) return false;

            for (int poll = 0; poll < 16; poll++) {
                Thread.sleep(3000);
                HttpJson.Resp pr = HttpJson.get("https://generativelanguage.googleapis.com/v1beta/" + opName + "?key=" + URLEncoder.encode(key, "UTF-8"), null, 15000);
                if (!pr.ok || pr.body == null) continue;
                JSONObject pj = new JSONObject(pr.body);
                if (!pj.optBoolean("done", false)) continue;

                String vidUri = pj.optJSONObject("response") != null
                    ? extractFirstVideoUrl(pj.optJSONObject("response").toString())
                    : "";
                if (!vidUri.isEmpty()) {
                    File out = new File(cacheDir, "veo_" + System.currentTimeMillis() + ".mp4");
                    Map<String, String> vh = new HashMap<>();
                    vh.put("x-goog-api-key", key);
                    if (HttpJson.downloadToFile(vidUri, vh, out, 35000)) {
                        media.tempFiles.add(out);
                        ClipSampler cs = new ClipSampler(out);
                        if (cs.sampleAt(0.1f) != null) {
                            media.sceneClips[0] = cs;
                            return true;
                        }
                        cs.close();
                    }
                }
                break;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean fillGoogleFlowVideo(MediaPrefsAdapter prefs, StoryScript script, File cacheDir, PreparedMedia media) {
        try {
            com.israil.jarvisos.JarvisRuntimeHost host = com.israil.jarvisos.JarvisRuntimeHost.getIfCreated();
            com.israil.jarvisos.AgentNativeEngine.BrowserBridge bb = host != null ? host.getBrowserBridge() : null;
            if (bb == null) return false;
            String prompt = buildSceneVideoPrompt(script, 0);
            File out = new File(cacheDir, "gflow_" + System.currentTimeMillis() + ".mp4");
            JSONObject r = new JSONObject(bb.generateGoogleFlowVideoJson(prompt, script != null ? script.aspectMode : 0, out.getAbsolutePath()));
            if (r != null && !r.optBoolean("ok", false)) {
                String err = r.optString("error", "");
                if (!err.isEmpty()) prefs.addLog("Google Flow: " + err);
                return false;
            }
            if (out.isFile() && out.length() > 16384) {
                media.tempFiles.add(out);
                ClipSampler cs = new ClipSampler(out);
                if (cs.sampleAt(0.1f) != null) {
                    media.sceneClips[0] = cs;
                    return true;
                }
                cs.close();
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean fillCustomVideoApi(MediaPrefsAdapter prefs, StoryScript script, File cacheDir, PreparedMedia media) {
        try {
            String endpoint = prefs.getCustomVideoUrl();
            if (endpoint.isEmpty()) return false;
            Map<String, String> h = new HashMap<>();
            if (!prefs.getCustomVideoKey().isEmpty()) {
                h.put("Authorization", "Bearer " + prefs.getCustomVideoKey());
            }
            String prompt = sanitizePrompt(script.title + ". " + (script.scenes.isEmpty() ? "" : script.scenes.get(0).subtitle));
            JSONObject body = new JSONObject().put("prompt", prompt);
            if (!prefs.getCustomVideoModel().isEmpty()) body.put("model", prefs.getCustomVideoModel());
            body.put("aspect_ratio", script.aspectMode == 0 ? "9:16" : "16:9");

            HttpJson.Resp r = HttpJson.postJson(endpoint, h, body.toString(), 45000);
            if (!r.ok || r.body == null) return false;

            String vidUrl = extractFirstVideoUrl(r.body);
            if (vidUrl.isEmpty()) return false;
            File out = new File(cacheDir, "custom_vid_" + System.currentTimeMillis() + ".mp4");
            if (HttpJson.downloadToFile(vidUrl, h, out, 35000)) {
                media.tempFiles.add(out);
                ClipSampler cs = new ClipSampler(out);
                if (cs.sampleAt(0.1f) != null) {
                    media.sceneClips[0] = cs;
                    return true;
                }
                cs.close();
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean fillWireflowVideo(MediaPrefsAdapter prefs, StoryScript script, File cacheDir, PreparedMedia media) {
        try {
            String key = prefs.getNamedVideoKey("wireflow");
            if (key.isEmpty()) return false;
            Map<String, String> h = new HashMap<>();
            h.put("Authorization", "Bearer " + key);
            h.put("User-Agent", "JarvisOS/8.2");
            String base = "https://www.wireflow.ai/api/v1";
            String wid = prefs.getVideoModel("wireflow_workflow_id", "");
            if (wid.isEmpty()) {
                HttpJson.Resp lr = HttpJson.get(base + "/workflows", h, 10000);
                if (lr.ok && lr.body != null) {
                    JSONArray wfs = new JSONObject(lr.body).optJSONArray("data");
                    if (wfs != null) {
                        for (int i = 0; i < wfs.length(); i++) {
                            JSONObject w = wfs.optJSONObject(i);
                            if (w == null || !w.optBoolean("isActive", false)) continue;
                            String wn = w.optString("name", "").toLowerCase(Locale.US);
                            if (wid.isEmpty() || wn.contains("motion") || wn.contains("video") || wn.contains("reel")) {
                                wid = w.optString("id", "");
                                if (wn.contains("motion") || wn.contains("video") || wn.contains("reel")) break;
                            }
                        }
                    }
                }
            }
            if (wid.isEmpty()) return false;
            JSONObject inputs = new JSONObject();
            String headTxt = sanitizePrompt(script.title);
            if (headTxt.length() > 60) headTxt = headTxt.substring(0, 60);
            String subTxt = sanitizePrompt(script.scenes.isEmpty() ? script.title : script.scenes.get(0).subtitle);
            if (subTxt.length() > 140) subTxt = subTxt.substring(0, 140);
            try {
                HttpJson.Resp wr = HttpJson.get(base + "/workflows/" + wid, h, 10000);
                if (wr.ok && wr.body != null) {
                    JSONArray nodes = new JSONObject(wr.body).optJSONArray("nodes");
                    int idx = 0;
                    if (nodes != null) {
                        for (int i = 0; i < nodes.length(); i++) {
                            JSONObject nd = nodes.optJSONObject(i);
                            if (nd == null) continue;
                            String nt = nd.optJSONObject("data") != null ? nd.getJSONObject("data").optString("nodeType", "") : "";
                            if (nt.contains("input") && !nd.optString("id", "").isEmpty()) {
                                inputs.put(nd.getString("id"), idx++ == 0 ? headTxt : subTxt);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
            if (inputs.length() == 0) {
                inputs.put("headline", headTxt).put("tagline", subTxt).put("prompt", subTxt).put("topic", headTxt);
            }
            HttpJson.Resp r = HttpJson.postJson(base + "/workflows/" + wid + "/run", h, new JSONObject().put("inputs", inputs).toString(), 25000);
            if (!r.ok || r.body == null) return false;
            JSONObject rj = new JSONObject(r.body);
            String execId = rj.optString("executionId", rj.optString("id", rj.optJSONObject("data") != null ? rj.getJSONObject("data").optString("executionId", "") : ""));
            if (execId.isEmpty()) return attachClipUrlToScene(extractFirstVideoUrl(r.body), null, cacheDir, "wf", media, 0);
            for (int poll = 0; poll < 28; poll++) {
                Thread.sleep(3000);
                HttpJson.Resp pr = HttpJson.get(base + "/workflows/executions/" + URLEncoder.encode(execId, "UTF-8") + "/poll", h, 12000);
                if (!pr.ok || pr.body == null) continue;
                String vu = extractFirstVideoUrl(pr.body);
                if (!vu.isEmpty() && attachClipUrlToScene(vu, null, cacheDir, "wf", media, 0)) return true;
                String st = new JSONObject(pr.body).optString("status", "").toUpperCase(Locale.US);
                if ("FAILED".equals(st) || "ERROR".equals(st) || "CANCELLED".equals(st) || "COMPLETED".equals(st)) break;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean fillAsyncRestVideo(String pid, MediaPrefsAdapter prefs, StoryScript script, File cacheDir, PreparedMedia media) {
        try {
            String platId = "302ai_video".equals(pid) ? "302ai" : pid.replace("_video", "");
            String key = prefs.getNamedVideoKey(platId);
            if (key.isEmpty()) return false;
            String ar = script.aspectMode == 0 ? "9:16" : "16:9";
            int count = Math.min(3, Math.max(1, script != null && script.scenes != null ? script.scenes.size() : 1));
            int attached = 0;
            for (int si = 0; si < count; si++) {
                String prompt = buildSceneVideoPrompt(script, si);
                if (prompt.length() > 350) prompt = prompt.substring(0, 350);
                Map<String, String> h = new HashMap<>();
                h.put("User-Agent", "JarvisOS/8.3");
                String submitUrl;
                String pollTpl;
                JSONObject body = new JSONObject();

                if ("kie_video".equals(pid)) {
                    h.put("Authorization", "Bearer " + key);
                    String model = prefs.getVideoModel("kie_video_model", "veo-3-1");
                    submitUrl = "https://api.kie.ai/api/v1/jobs/createTask";
                    pollTpl = "https://api.kie.ai/api/v1/jobs/recordInfo?taskId={tid}";
                    body.put("model", model).put("taskType", "TEXT_2_VIDEO")
                        .put("input", new JSONObject().put("prompt", prompt).put("aspectRatio", ar).put("aspect_ratio", ar));
                } else if ("wavespeed_video".equals(pid)) {
                    h.put("Authorization", "Bearer " + key);
                    String model = prefs.getVideoModel("wavespeed_video_model", "wavespeed-ai/wan-2.1/t2v-480p").replaceAll("^/+", "");
                    submitUrl = "https://api.wavespeed.ai/api/v3/" + model;
                    pollTpl = "https://api.wavespeed.ai/api/v3/predictions/{tid}/result";
                    body.put("prompt", prompt).put("duration", 5);
                } else if ("piapi_video".equals(pid)) {
                    h.put("X-API-Key", key);
                    String model = prefs.getVideoModel("piapi_video_model", "kling");
                    submitUrl = "https://api.piapi.ai/api/v1/task";
                    pollTpl = "https://api.piapi.ai/api/v1/task/{tid}";
                    body.put("model", model).put("task_type", "video_generation")
                        .put("input", new JSONObject().put("version", "2.6").put("mode", "std").put("duration", 5).put("aspect_ratio", ar).put("prompt", prompt));
                } else if ("eachlabs_video".equals(pid)) {
                    h.put("X-API-Key", key);
                    String model = prefs.getVideoModel("eachlabs_video_model", "bytedance-seedance-2-6-flash-text-to-video");
                    submitUrl = "https://api.eachlabs.ai/v1/prediction";
                    pollTpl = "https://api.eachlabs.ai/v1/prediction/{tid}";
                    body.put("model", model).put("safety_identifier", "jarvis-studio-user")
                        .put("input", new JSONObject().put("prompt", prompt).put("aspect_ratio", ar));
                } else if ("minimax_video".equals(pid)) {
                    h.put("Authorization", "Bearer " + key);
                    String model = prefs.getVideoModel("minimax_video_model", "MiniMax-Hailuo-2.3");
                    submitUrl = "https://api.minimax.io/v1/video_generation";
                    pollTpl = "https://api.minimax.io/v1/query/video_generation?task_id={tid}";
                    body.put("model", model).put("prompt", prompt).put("duration", 6).put("resolution", "768P");
                } else if ("302ai_video".equals(pid)) {
                    h.put("Authorization", "Bearer " + key);
                    submitUrl = "https://api.302.ai/302/submit/wan-t2v";
                    pollTpl = "https://api.302.ai/302/submit/wan-t2v/status?request_id={tid}";
                    body.put("prompt", prompt);
                } else if ("luma_video".equals(pid)) {
                    h.put("Authorization", "Bearer " + key);
                    h.put("Accept", "application/json");
                    String model = prefs.getVideoModel("luma_video_model", "ray-2");
                    submitUrl = "https://api.lumalabs.ai/dream-machine/v1/generations";
                    pollTpl = "https://api.lumalabs.ai/dream-machine/v1/generations/{tid}";
                    body.put("prompt", prompt).put("model", model).put("resolution", "720p").put("duration", "5s").put("aspect_ratio", ar);
                } else {
                    return false;
                }

                HttpJson.Resp r = HttpJson.postJson(submitUrl, h, body.toString(), 25000);
                if (!r.ok || r.body == null) {
                    if (si == 0) return false;
                    break;
                }
                String directVu = extractFirstVideoUrl(r.body);
                if (!directVu.isEmpty()) {
                    if (attachClipUrlToScene(directVu, null, cacheDir, platId + "_s" + si, media, si)) attached++;
                    continue;
                }
                JSONObject rj = new JSONObject(r.body);
                JSONObject dObj = rj.optJSONObject("data");
                String tid = rj.optString("task_id", rj.optString("taskId", rj.optString("predictionID",
                        rj.optString("request_id", rj.optString("id", dObj != null ? dObj.optString("task_id", dObj.optString("taskId", dObj.optString("id", ""))) : "")))));
                if (tid.isEmpty()) {
                    if (si == 0) return false;
                    break;
                }
                String pollUrl = pollTpl.replace("{tid}", URLEncoder.encode(tid, "UTF-8"));
                for (int poll = 0; poll < 26; poll++) {
                    Thread.sleep(3000);
                    HttpJson.Resp pr = HttpJson.get(pollUrl, h, 15000);
                    if (!pr.ok || pr.body == null) continue;
                    String vu = extractFirstVideoUrl(pr.body);
                    JSONObject pj = new JSONObject(pr.body);
                    JSONObject pd = pj.optJSONObject("data");
                    if (vu.isEmpty() && "minimax_video".equals(pid)) {
                        String fid = pj.optString("file_id", pd != null ? pd.optString("file_id", "") : "");
                        if (!fid.isEmpty()) {
                            HttpJson.Resp fr = HttpJson.get("https://api.minimax.io/v1/files/retrieve?file_id=" + URLEncoder.encode(fid, "UTF-8"), h, 15000);
                            if (fr.ok && fr.body != null) vu = extractFirstVideoUrl(fr.body);
                        }
                    }
                    if (!vu.isEmpty()) {
                        if (attachClipUrlToScene(vu, null, cacheDir, platId + "_s" + si, media, si)) attached++;
                        break;
                    }
                    String st = pj.optString("status", pj.optString("state", pd != null ? pd.optString("status", pd.optString("state", "")) : "")).toLowerCase(Locale.US);
                    if ("failed".equals(st) || "error".equals(st) || "canceled".equals(st) || "cancelled".equals(st) || "fail".equals(st)
                            || "completed".equals(st) || "succeeded".equals(st) || "success".equals(st)) break;
                }
            }
            return attached > 0;
        } catch (Exception ignored) {}
        return false;
    }

    public static JSONArray searchMediaPreviewJson(String provider, String query, String orientation, int limit) {
        return searchMediaPreviewJson(null, provider, query, orientation, limit);
    }

    public static JSONArray searchMediaPreviewJson(MediaPrefsAdapter prefs, String provider, String query, String orientation, int limit) {
        try {
            if ("documentary_free".equals(provider)) {
                JSONArray combined = searchNasaVideos(query, Math.max(2, limit / 2));
                JSONArray wv = searchWikimediaVideos(query, Math.max(2, limit / 2));
                for (int i = 0; i < wv.length() && combined.length() < limit; i++) combined.put(wv.optJSONObject(i));
                return combined;
            }
            if ("klipy_gif".equals(provider) || "giphy_gif".equals(provider) || "wikimedia_gif".equals(provider)) {
                String k = prefs != null ? prefs.getKlipyKey() : "";
                String g = prefs != null ? prefs.getGiphyKey() : "";
                return searchGifsAndStickers(k, g, query, limit);
            }
            if ("pollinations_motion".equals(provider)) {
                JSONArray arr = new JSONArray();
                String q = sanitizePrompt(query);
                if (q.isEmpty()) q = "futuristic neon anime hero";
                for (int i = 0; i < Math.min(4, limit); i++) {
                    String u = "https://image.pollinations.ai/prompt/" + URLEncoder.encode(q + ", scene " + (i + 1), "UTF-8")
                        + "?width=540&height=960&nologo=true&seed=" + (500 + i);
                    arr.put(new JSONObject().put("title", q + " #" + (i + 1)).put("url", u).put("type", "image"));
                }
                return arr;
            }
            if ("wikimedia_stock".equals(provider)) {
                String q = sanitizePrompt(query);
                if (q.isEmpty()) q = "space technology nature";
                String wmUrl = "https://commons.wikimedia.org/w/api.php?action=query&generator=search&gsrsearch="
                    + URLEncoder.encode(q + " filetype:bitmap", "UTF-8")
                    + "&gsrnamespace=6&gsrlimit=" + (limit * 2)
                    + "&prop=imageinfo&iiprop=url|mime&iiurlwidth=900&format=json";
                Map<String, String> h = new HashMap<>();
                h.put("User-Agent", "JarvisOS/7.9");
                HttpJson.Resp r = HttpJson.get(wmUrl, h, 14000);
                JSONArray arr = new JSONArray();
                if (r.ok && r.body != null) {
                    JSONObject pages = new JSONObject(r.body).optJSONObject("query") != null
                        ? new JSONObject(r.body).getJSONObject("query").optJSONObject("pages")
                        : null;
                    if (pages != null) {
                        java.util.Iterator<String> keys = pages.keys();
                        while (keys.hasNext() && arr.length() < limit) {
                            JSONObject pg = pages.getJSONObject(keys.next());
                            JSONArray ii = pg.optJSONArray("imageinfo");
                            if (ii == null || ii.length() == 0) continue;
                            JSONObject info = ii.getJSONObject(0);
                            if (!info.optString("mime", "").startsWith("image/")) continue;
                            String u = info.optString("thumburl", info.optString("url", ""));
                            if (!u.isEmpty()) {
                                arr.put(new JSONObject()
                                    .put("title", pg.optString("title", "").replace("File:", ""))
                                    .put("url", u)
                                    .put("type", "image"));
                            }
                        }
                    }
                }
                return arr;
            }
        } catch (Exception ignored) {}
        return new JSONArray();
    }

    public static JSONArray searchPexels(String key, String query, String orientation, int limit) {
        JSONArray arr = new JSONArray();
        try {
            Map<String, String> h = new HashMap<>();
            h.put("Authorization", key);
            String url = "https://api.pexels.com/videos/search?query=" + URLEncoder.encode(query, "UTF-8")
                + "&orientation=" + orientation + "&per_page=" + limit;
            HttpJson.Resp r = HttpJson.get(url, h, 14000);
            if (r.ok && r.body != null) {
                JSONArray vids = new JSONObject(r.body).optJSONArray("videos");
                if (vids != null) {
                    for (int i = 0; i < vids.length(); i++) {
                        JSONArray files = vids.getJSONObject(i).optJSONArray("video_files");
                        if (files == null || files.length() == 0) continue;
                        String pick = files.getJSONObject(0).optString("link", "");
                        for (int j = 0; j < files.length(); j++) {
                            JSONObject vf = files.getJSONObject(j);
                            if ("video/mp4".equals(vf.optString("file_type")) && vf.optInt("height") >= 480 && vf.optInt("height") <= 1280) {
                                pick = vf.optString("link", pick);
                                break;
                            }
                        }
                        if (!pick.isEmpty()) {
                            arr.put(new JSONObject().put("title", "Pexels #" + (i + 1)).put("url", pick).put("type", "video"));
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return arr;
    }

    public static JSONArray searchPixabay(String key, String query, int limit) {
        JSONArray arr = new JSONArray();
        try {
            String url = "https://pixabay.com/api/videos/?key=" + URLEncoder.encode(key, "UTF-8")
                + "&q=" + URLEncoder.encode(query, "UTF-8") + "&per_page=" + limit;
            HttpJson.Resp r = HttpJson.get(url, null, 14000);
            if (r.ok && r.body != null) {
                JSONArray hits = new JSONObject(r.body).optJSONArray("hits");
                if (hits != null) {
                    for (int i = 0; i < hits.length(); i++) {
                        JSONObject videos = hits.getJSONObject(i).optJSONObject("videos");
                        if (videos == null) continue;
                        String u = "";
                        if (videos.optJSONObject("medium") != null) u = videos.getJSONObject("medium").optString("url", "");
                        if (u.isEmpty() && videos.optJSONObject("small") != null) u = videos.getJSONObject("small").optString("url", "");
                        if (!u.isEmpty()) {
                            arr.put(new JSONObject().put("title", "Pixabay #" + (i + 1)).put("url", u).put("type", "video"));
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return arr;
    }

    private static byte[] downloadPostBinary(String urlStr, Map<String, String> headers, String jsonBody, int timeoutMs) {
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection) new java.net.URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
            }
            byte[] b = jsonBody.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(b.length);
            try (java.io.OutputStream os = conn.getOutputStream()) { os.write(b); }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            try (java.io.InputStream is = conn.getInputStream();
                 java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
                byte[] buf = new byte[16384];
                int n, total = 0;
                while ((n = is.read(buf)) != -1) {
                    total += n;
                    if (total > 35_000_000) return null;
                    bos.write(buf, 0, n);
                }
                return bos.toByteArray();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static Bitmap decodeScaledBitmap(byte[] bytes, int targetW, int targetH) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            int sample = 1;
            while ((opts.outWidth / sample) > targetW * 2 && (opts.outHeight / sample) > targetH * 2) {
                sample *= 2;
            }
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        } catch (Exception e) {
            return null;
        }
    }

    private static final java.util.regex.Pattern EXPLICIT_AI_VID_PATTERN = java.util.regex.Pattern.compile(
            "\\b(ai\\s+video|real\\s+video|realistic|photoreal(?:istic)?|cinematic\\s+video|anime|cartoon|"
            + "fight|battle|goku|gojo|superhero|stock\\s+video|footage|b-roll|wireflow|google[\\s_-]?flow|"
            + "labs\\.google|kie(?:\\.ai)?|wavespeed|piapi|eachlabs|minimax|hailuo|302\\.ai|luma|fal(?:\\.ai)?|"
            + "replicate|veo|runway|higgsfield|kling|wan\\s?2?(?:\\.\\d)?|heygen|sora|pexels|pixabay|"
            + "zerogpu|hfspace|hf_zerogpu|cogvideo|ltx)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);

    public static boolean hasExplicitAiVideoKeyword(String rawText) {
        if (rawText == null || rawText.trim().isEmpty()) return false;
        return EXPLICIT_AI_VID_PATTERN.matcher(rawText).find();
    }

    private static final java.util.regex.Pattern EXPLICIT_THREE_PATTERN = java.util.regex.Pattern.compile(
            "\\b(threejs|three\\.js|threejs_3d|threejs_hybrid|3d\\s+hybrid|remotion_three|@remotion/three|remotion\\s+three|"
            + "threecanvas|zach[-_\\s]?3d|zach[-_\\s]?d[-_\\s]?films|claude[-_\\s]?animation[-_\\s]?skills|"
            + "low[-_\\s]?poly|3d\\s+breakdown|3d\\s+explainer|3d\\s+animation|webgl\\s+3d)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);

    public static boolean hasExplicitThreeJsKeyword(String rawText) {
        if (rawText == null || rawText.trim().isEmpty()) return false;
        return EXPLICIT_THREE_PATTERN.matcher(rawText).find();
    }

    private static boolean isAiAnimPrompt(StoryScript script) {
        if (script == null) return false;
        StringBuilder sb = new StringBuilder();
        if (script.title != null) sb.append(script.title).append(' ');
        if (script.scenes != null) {
            for (StoryScript.Scene sc : script.scenes) {
                if (sc.subtitle != null) sb.append(sc.subtitle).append(' ');
            }
        }
        return hasExplicitAiVideoKeyword(sb.toString());
    }

    private static boolean fillHfZeroGpuVideo(MediaPrefsAdapter prefs, StoryScript script, File cacheDir, PreparedMedia media) {
        String tok = prefs.getHfVideoToken();
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", "JarvisOS/8.4.4");
        h.put("Accept", "application/json, text/event-stream");
        if (tok != null && !tok.isEmpty()) h.put("Authorization", "Bearer " + tok);
        int count = Math.min(2, Math.max(1, script != null && script.scenes != null ? script.scenes.size() : 1));
        int wUi = (script != null && script.aspectMode == 0) ? 512 : 704;
        int hUi = (script != null && script.aspectMode == 0) ? 704 : 512;
        int attached = 0;
        for (int si = 0; si < count; si++) {
            String prompt = buildSceneVideoPrompt(script, si);
            String[][] targets = {
                {"https://lightricks-ltx-video-distilled.hf.space", "/text_to_video"},
                {"https://zai-org-cogvideox-2b-space.hf.space", "/generate"}
            };
            for (String[] sp : targets) {
                try {
                    JSONArray arr = new JSONArray();
                    if ("/text_to_video".equals(sp[1])) {
                        arr.put(prompt).put("worst quality, inconsistent motion, blurry, jittery, distorted")
                           .put(JSONObject.NULL).put(JSONObject.NULL)
                           .put(hUi).put(wUi).put("text-to-video").put(3.0).put(25).put(42 + si).put(true).put(3.0).put(true);
                    } else {
                        arr.put(prompt).put(30).put(6.0);
                    }
                    HttpJson.Resp r = HttpJson.postJson(sp[0] + "/gradio_api/call" + sp[1], h, new JSONObject().put("data", arr).toString(), 18000);
                    if (!r.ok || r.body == null) continue;
                    String evId = new JSONObject(r.body).optString("event_id", "");
                    if (evId.isEmpty()) continue;
                    HttpJson.Resp sr = HttpJson.get(sp[0] + "/gradio_api/call" + sp[1] + "/" + URLEncoder.encode(evId, "UTF-8"), h, 115000);
                    if (!sr.ok || sr.body == null) continue;
                    if (sr.body.contains("event: error") && !sr.body.contains("event: complete")) continue;
                    String vidU = extractFirstVideoUrl(sr.body);
                    if (vidU.isEmpty()) {
                        java.util.regex.Matcher mp = java.util.regex.Pattern.compile("\"path\"\\s*:\\s*\"([^\"]+\\.mp4[^\"]*)\"").matcher(sr.body);
                        if (mp.find()) vidU = sp[0] + "/gradio_api/file=" + mp.group(1);
                    }
                    Map<String, String> dlHdr = (tok != null && !tok.isEmpty()) ? h : null;
                    if (!vidU.isEmpty() && attachClipUrlToScene(vidU, dlHdr, cacheDir, "hfzero_s" + si, media, si)) {
                        attached++;
                        break;
                    }
                } catch (Exception ignored) {}
            }
        }
        return attached > 0;
    }

    private static String extractFirstVideoUrl(String jsonOrText) {
        if (jsonOrText == null || jsonOrText.isEmpty()) return "";
        String clean = jsonOrText.replace("\\/", "/");
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("https://[^\"'\\s\\\\]+\\.(?:mp4|webm|mov)(?:\\?[^\"'\\s\\\\]*)?", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(clean);
        if (m.find()) return m.group(0);
        java.util.regex.Matcher m2 = java.util.regex.Pattern.compile("\"(?:uri|url|video_url|download_url)\"\\s*:\\s*\"(https://[^\"]+)\"").matcher(clean);
        if (m2.find()) return m2.group(1);
        return "";
    }

    private static String sanitizePrompt(String s) {
        if (s == null) return "";
        return s.replaceAll("[#*_`\\[\\]{}()]+", " ").replaceAll("\\s+", " ").trim();
    }
}
