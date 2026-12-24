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
        private boolean broken = false;

        public ClipSampler(File mp4) {
            try {
                mmr = new MediaMetadataRetriever();
                mmr.setDataSource(mp4.getAbsolutePath());
                String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) durationMs = Math.max(500L, Long.parseLong(d));
            } catch (Exception e) {
                broken = true;
                close();
            }
        }

        public Bitmap sampleAt(float sceneProgress) {
            if (broken || mmr == null) return null;
            long posMs = (long) (Math.max(0f, Math.min(0.99f, sceneProgress)) * durationMs);
            long bucket = posMs / 125L; // ~8 decoded keyframes/sec, zero heap bloat
            if (bucket == lastBucket && cachedBmp != null && !cachedBmp.isRecycled()) {
                return cachedBmp;
            }
            try {
                Bitmap raw = mmr.getFrameAtTime(posMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (raw == null) raw = mmr.getFrameAtTime(posMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST);
                if (raw != null) {
                    if (cachedBmp != null && !cachedBmp.isRecycled()) cachedBmp.recycle();
                    cachedBmp = raw;
                    lastBucket = bucket;
                }
            } catch (Exception ignored) {}
            return cachedBmp;
        }

        public void close() {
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
        public final Bitmap[] sceneImages = new Bitmap[MAX_SCENES];
        public final ClipSampler[] sceneClips = new ClipSampler[MAX_SCENES];
        public final List<File> tempFiles = new ArrayList<>();

        public Bitmap backdropFor(int sceneIdx, float sceneProgress) {
            int idx = Math.max(0, Math.min(MAX_SCENES - 1, sceneIdx));
            if (sceneClips[idx] != null) {
                Bitmap f = sceneClips[idx].sampleAt(sceneProgress);
                if (f != null && !f.isRecycled()) return f;
            }
            if (sceneClips[0] != null) {
                Bitmap f0 = sceneClips[0].sampleAt((sceneIdx * 0.10f) + (sceneProgress * 0.10f));
                if (f0 != null && !f0.isRecycled()) return f0;
            }
            if (sceneImages[idx] != null && !sceneImages[idx].isRecycled()) {
                return sceneImages[idx];
            }
            for (Bitmap b : sceneImages) {
                if (b != null && !b.isRecycled()) return b;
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

    public static PreparedMedia prepareForRender(Context ctx, MediaPrefsAdapter prefs, StoryScript script, int width, int height, StatusCallback cb) {
        PreparedMedia media = new PreparedMedia();
        String chosen = prefs.getVideoProvider();
        if ("auto2d_pro".equals(chosen) || "auto3d_pro".equals(chosen)) {
            return media;
        }

        boolean hasAiStudioGemKey = !firstAiStudioKey(prefs).isEmpty();
        List<String> order = new ArrayList<>();
        if ("auto_cascade".equals(chosen)) {
            if (!prefs.getHfVideoToken().isEmpty()) order.add("hf_video");
            if (hasAiStudioGemKey) order.add("gemini_imagen");
            if (!prefs.getPexelsKey().isEmpty()) order.add("pexels_stock");
            if (!prefs.getPixabayKey().isEmpty()) order.add("pixabay_stock");
            if (!prefs.getCustomVideoUrl().isEmpty()) order.add("custom_video_api");
            order.add("pollinations_motion");
            order.add("archive_stock");
            order.add("wikimedia_stock");
        } else {
            order.add(chosen);
            if (!"pollinations_motion".equals(chosen)) order.add("pollinations_motion");
            if (!"archive_stock".equals(chosen)) order.add("archive_stock");
            if (!"wikimedia_stock".equals(chosen)) order.add("wikimedia_stock");
        }

        File cacheDir = new File(ctx.getCacheDir(), "video_providers");
        if (!cacheDir.exists()) cacheDir.mkdirs();

        for (String pid : order) {
            try {
                boolean ok = false;
                if ("pollinations_motion".equals(pid)) {
                    if (cb != null) cb.onStage("Generating studio AI visuals...");
                    ok = fillPollinationsImages(script, width, height, media);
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
                } else if ("gemini_veo".equals(pid) && hasAiStudioGemKey) {
                    if (cb != null) cb.onStage("Generating Google Veo AI Video...");
                    ok = fillGeminiVeoVideo(prefs, script, cacheDir, media);
                } else if ("custom_video_api".equals(pid) && !prefs.getCustomVideoUrl().isEmpty()) {
                    if (cb != null) cb.onStage("Fetching video from Custom AI endpoint...");
                    ok = fillCustomVideoApi(prefs, script, cacheDir, media);
                }

                if (ok) {
                    media.providerUsed = pid;
                    media.providerLabel = labelFor(pid);
                    prefs.addLog("Video Engine active: " + media.providerLabel);
                    return media;
                }
            } catch (Exception e) {
                prefs.addLog("Video Provider (" + pid + ") skipped: " + e.getMessage());
            }
        }

        prefs.addLog("Video Engine: JarvisOS Media GPU Offline active");
        return media;
    }

    private static String firstAiStudioKey(MediaPrefsAdapter prefs) {
        for (String k : prefs.getGeminiKeyPool()) {
            if (k != null && !k.isEmpty() && !k.startsWith("AQ.")) return k;
        }
        return "";
    }

    private static String labelFor(String pid) {
        if ("pollinations_motion".equals(pid)) return "Pollinations AI Studio Motion";
        if ("archive_stock".equals(pid)) return "Archive.org HD B-Roll";
        if ("gemini_imagen".equals(pid)) return "Gemini Imagen -> 3D Depth";
        if ("wikimedia_stock".equals(pid)) return "HD Stock -> 3D Camera";
        if ("pexels_stock".equals(pid)) return "Pexels HD Video";
        if ("pixabay_stock".equals(pid)) return "Pixabay HD Video";
        if ("hf_video".equals(pid)) return "HuggingFace AI Video";
        if ("gemini_veo".equals(pid)) return "Google Veo AI Video";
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

    private static boolean fillWikimediaImages(StoryScript script, int w, int h, PreparedMedia media) {
        String topic = sanitizePrompt(script.title);
        if (topic.isEmpty()) topic = "futuristic technology space city";
        JSONArray items = searchMediaPreviewJson("wikimedia_stock", topic, w < h ? "portrait" : "landscape", 6);
        int loaded = 0;
        for (int i = 0; i < Math.min(6, items.length()); i++) {
            String url = items.optJSONObject(i).optString("url", "");
            if (url.isEmpty()) continue;
            byte[] bytes = HttpJson.downloadBytes(url, null, 15000, 6_000_000);
            if (bytes != null) {
                Bitmap bmp = decodeScaledBitmap(bytes, w, h);
                if (bmp != null) {
                    media.sceneImages[i] = bmp;
                    loaded++;
                }
            }
        }
        return loaded > 0;
    }

    private static boolean fillPexelsClips(String key, StoryScript script, File cacheDir, PreparedMedia media) {
        String topic = sanitizePrompt(script.title);
        if (topic.isEmpty()) topic = "futuristic technology abstract";
        JSONArray items = searchPexels(key, topic, script.aspectMode == 0 ? "portrait" : "landscape", 4);
        return downloadVideoClipsToSamplers(items, cacheDir, "px", media);
    }

    private static boolean fillPixabayClips(String key, StoryScript script, File cacheDir, PreparedMedia media) {
        String topic = sanitizePrompt(script.title);
        if (topic.isEmpty()) topic = "space neon city";
        JSONArray items = searchPixabay(key, topic, 4);
        return downloadVideoClipsToSamplers(items, cacheDir, "pb", media);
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
        for (int i = 0; i < Math.min(MAX_SCENES, items.length()); i++) {
            String url = items.optJSONObject(i).optString("url", "");
            if (url.isEmpty()) continue;
            File out = new File(cacheDir, prefix + "_" + System.currentTimeMillis() + "_" + i + ".mp4");
            if (HttpJson.downloadToFile(url, null, out, 28000)) {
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

    private static boolean fillHuggingFaceVideo(MediaPrefsAdapter prefs, StoryScript script, File cacheDir, PreparedMedia media) {
        try {
            String model = prefs.getHfVideoModel();
            String url = "https://router.huggingface.co/hf-inference/models/" + model;
            Map<String, String> h = new HashMap<>();
            h.put("Authorization", "Bearer " + prefs.getHfVideoToken());
            String prompt = sanitizePrompt(script.title + ". " + (script.scenes.isEmpty() ? "" : script.scenes.get(0).subtitle)) + ", cinematic 4k smooth motion";
            byte[] mp4Bytes = downloadPostBinary(url, h, new JSONObject().put("inputs", prompt).toString(), 60000);
            if (mp4Bytes != null && mp4Bytes.length > 8192) {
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

    public static JSONArray searchMediaPreviewJson(String provider, String query, String orientation, int limit) {
        try {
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

    private static String extractFirstVideoUrl(String jsonOrText) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("https://[^\"'\\s]+\\.(?:mp4|webm|mov)(?:\\?[^\"'\\s]*)?", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(jsonOrText);
        if (m.find()) return m.group(0);
        java.util.regex.Matcher m2 = java.util.regex.Pattern.compile("\"uri\"\\s*:\\s*\"(https://[^\"]+)\"").matcher(jsonOrText);
        if (m2.find()) return m2.group(1);
        return "";
    }

    private static String sanitizePrompt(String s) {
        if (s == null) return "";
        return s.replaceAll("[#*_`\\[\\]{}()]+", " ").replaceAll("\\s+", " ").trim();
    }
}
