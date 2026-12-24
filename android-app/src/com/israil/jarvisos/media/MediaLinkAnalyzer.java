package com.israil.jarvisos.media;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.Html;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Smart URL, YouTube Video, Website Blueprint, and Small Video/File/Image Analyzer for JARVIS AI.
 * Extracts rich context from YouTube watch/shorts links (oEmbed, description, duration, tags,
 * captions transcript, thumbnail), websites (title, palette, headings, nav, CTAs, text), or local
 * attached media (video keyframes via MediaMetadataRetriever, scaled photos, small text files).
 */
public class MediaLinkAnalyzer {

    public static class PendingAttachment {
        public String name = "";
        public String kind = "file"; // image | video | file
        public String mime = "application/octet-stream";
        public String localPath = "";
        public long sizeBytes = 0L;
        public long durationMs = 0L;
        public int width = 0;
        public int height = 0;
        public String textPreview = "";
        public List<byte[]> frames = new ArrayList<>();

        public JSONObject toUiSummaryJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", true);
                o.put("name", name);
                o.put("kind", kind);
                o.put("mime", mime);
                o.put("size", sizeBytes);
                o.put("durationSec", durationMs > 0 ? Math.max(1, Math.round(durationMs / 1000.0)) : 0);
                o.put("width", width);
                o.put("height", height);
                o.put("frameCount", frames != null ? frames.size() : 0);
                o.put("hasTextPreview", textPreview != null && !textPreview.isEmpty());
            } catch (Exception ignored) {}
            return o;
        }
    }

    private static final Object ATT_LOCK = new Object();
    private static PendingAttachment pendingAttachment = null;
    private static String lastAttachedVideoPath = "";
    private static List<byte[]> lastAttachedFrames = new ArrayList<>();

    public static void setPendingAttachment(PendingAttachment att) {
        synchronized (ATT_LOCK) {
            pendingAttachment = att;
            if (att != null && "video".equals(att.kind)) {
                if (att.localPath != null && !att.localPath.isEmpty()) lastAttachedVideoPath = att.localPath;
                if (att.frames != null && !att.frames.isEmpty()) lastAttachedFrames = new ArrayList<>(att.frames);
            } else if (att != null && "image".equals(att.kind) && att.frames != null && !att.frames.isEmpty()) {
                lastAttachedFrames = new ArrayList<>(att.frames);
            }
        }
    }

    public static String getLastAttachedVideoPath() {
        synchronized (ATT_LOCK) {
            return lastAttachedVideoPath == null ? "" : lastAttachedVideoPath;
        }
    }

    public static List<byte[]> getLastAttachedFrames() {
        synchronized (ATT_LOCK) {
            return new ArrayList<>(lastAttachedFrames);
        }
    }

    public static List<byte[]> sampleFramesFromVideoPath(String videoPath, int maxFrames) {
        List<byte[]> frames = new ArrayList<>();
        if (videoPath == null || videoPath.trim().isEmpty()) return frames;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(videoPath);
            String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            long durMs = durStr != null ? Long.parseLong(durStr) : 8000L;
            long durUs = Math.max(1_000_000L, durMs * 1000L);
            int n = Math.max(2, Math.min(6, maxFrames));
            for (int i = 0; i < n; i++) {
                double pct = 0.08 + (0.84 * i / Math.max(1, n - 1));
                Bitmap bmp = mmr.getFrameAtTime((long) (durUs * pct), MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (bmp != null) {
                    byte[] jpg = compressScaledJpeg(bmp, 640, 74);
                    bmp.recycle();
                    if (jpg != null) frames.add(jpg);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
        return frames;
    }

    public static PendingAttachment consumePendingAttachment() {
        synchronized (ATT_LOCK) {
            PendingAttachment cur = pendingAttachment;
            pendingAttachment = null;
            return cur;
        }
    }

    public static JSONObject getPendingAttachmentSummary() {
        synchronized (ATT_LOCK) {
            if (pendingAttachment == null) {
                JSONObject o = new JSONObject();
                try { o.put("ok", false); } catch (Exception ignored) {}
                return o;
            }
            return pendingAttachment.toUiSummaryJson();
        }
    }

    public static String extractYoutubeVideoId(String url) {
        if (url == null) return "";
        try {
            URL u = new URL(url.trim());
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
            if (!(host.contains("youtube.com") || "youtu.be".equals(host) || host.contains("youtube-nocookie.com"))) {
                return "";
            }
            String path = u.getPath() == null ? "" : u.getPath();
            if ("youtu.be".equals(host)) {
                String seg = path.replaceAll("^/+", "").split("/")[0];
                return seg.matches("[A-Za-z0-9_-]{11}") ? seg : "";
            }
            String q = u.getQuery() == null ? "" : u.getQuery();
            Matcher qm = Pattern.compile("(?:^|&)v=([A-Za-z0-9_-]{11})(?:&|$)").matcher(q);
            if (qm.find()) return qm.group(1);
            Matcher pm = Pattern.compile("^/(?:shorts|live|embed|v)/([A-Za-z0-9_-]{11})(?:[/?]|$)").matcher(path);
            return pm.find() ? pm.group(1) : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String unescapeHtml(String s) {
        if (s == null || s.isEmpty()) return "";
        return Html.fromHtml(s, Html.FROM_HTML_MODE_LEGACY).toString().replaceAll("\\s+", " ").trim();
    }

    private static JSONObject extractBalancedJsonAfter(String text, String marker) {
        if (text == null || marker == null) return new JSONObject();
        int idx = text.indexOf(marker);
        if (idx < 0) return new JSONObject();
        int start = text.indexOf('{', idx + marker.length());
        if (start < 0) return new JSONObject();
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        int limit = Math.min(text.length(), start + 650000);
        for (int i = start; i < limit; i++) {
            char ch = text.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (ch == '\\') esc = true;
                else if (ch == '"') inStr = false;
            } else {
                if (ch == '"') inStr = true;
                else if (ch == '{') depth++;
                else if (ch == '}') {
                    depth--;
                    if (depth == 0) {
                        try { return new JSONObject(text.substring(start, i + 1)); }
                        catch (Exception ignored) { return new JSONObject(); }
                    }
                }
            }
        }
        return new JSONObject();
    }

    private static String formatTranscriptXml(String xmlBody, int maxChars) {
        StringBuilder sb = new StringBuilder();
        Matcher tm = Pattern.compile("<text\\b([^>]*)>(.*?)</text>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(xmlBody);
        while (tm.find()) {
            String attrs = tm.group(1);
            String inner = tm.group(2);
            Matcher sm = Pattern.compile("start=\"([0-9.]+)\"").matcher(attrs);
            int sec = 0;
            if (sm.find()) {
                try { sec = (int) Float.parseFloat(sm.group(1)); } catch (Exception ignored) {}
            }
            String line = unescapeHtml(inner.replaceAll("<[^>]+>", " "));
            if (line.isEmpty()) continue;
            String row = String.format(Locale.US, "[%02d:%02d] %s\n", sec / 60, sec % 60, line);
            if (sb.length() + row.length() > maxChars) break;
            sb.append(row);
        }
        return sb.toString().trim();
    }

    private static byte[] fetchTinyImageBytes(String imageUrl, int timeoutMs) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(imageUrl).openConnection();
            c.setConnectTimeout(Math.min(timeoutMs, 4000));
            c.setReadTimeout(timeoutMs);
            if (c.getResponseCode() != 200) return null;
            try (InputStream is = c.getInputStream(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = is.read(buf)) != -1) {
                    total += n;
                    if (total > 2_000_000) return null;
                    bos.write(buf, 0, n);
                }
                return bos.toByteArray();
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static JSONObject analyzeUrlSmart(String targetUrl, int timeoutMs) {
        JSONObject out = new JSONObject();
        try {
            Map<String, String> wh = new HashMap<>();
            String lowUrl = targetUrl == null ? "" : targetUrl.toLowerCase(Locale.US);
            if (lowUrl.contains("instagram.com") || lowUrl.contains("instagr.am")
                    || lowUrl.contains("facebook.com") || lowUrl.contains("fb.watch")) {
                wh.put("User-Agent", "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)");
            } else {
                wh.put("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36");
            }
            wh.put("Accept-Language", "en-US,en;q=0.9,hi;q=0.8");

            String vid = extractYoutubeVideoId(targetUrl);
            if (!vid.isEmpty()) {
                String watchUrl = "https://www.youtube.com/watch?v=" + vid;
                String title = "", author = "", desc = "", transcript = "";
                String thumb = "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg";
                int durSec = 0;

                HttpJson.Resp oe = HttpJson.get(
                        "https://www.youtube.com/oembed?url=" + URLEncoder.encode(watchUrl, "UTF-8") + "&format=json",
                        wh, Math.min(timeoutMs, 5500));
                if (oe.ok && oe.body != null) {
                    try {
                        JSONObject j = new JSONObject(oe.body);
                        title = j.optString("title", "");
                        author = j.optString("author_name", "");
                        thumb = j.optString("thumbnail_url", thumb);
                    } catch (Exception ignored) {}
                }

                HttpJson.Resp wp = HttpJson.get(watchUrl, wh, timeoutMs);
                if (wp.ok && wp.body != null) {
                    JSONObject player = extractBalancedJsonAfter(wp.body, "ytInitialPlayerResponse =");
                    JSONObject vd = player.optJSONObject("videoDetails");
                    if (vd != null) {
                        if (title.isEmpty()) title = vd.optString("title", "");
                        if (author.isEmpty()) author = vd.optString("author", "");
                        durSec = vd.optInt("lengthSeconds", 0);
                        desc = vd.optString("shortDescription", "");
                        if (desc.length() > 2600) desc = desc.substring(0, 2600);
                    }
                    JSONObject caps = player.optJSONObject("captions");
                    JSONObject tl = caps != null ? caps.optJSONObject("playerCaptionsTracklistRenderer") : null;
                    JSONArray tracks = tl != null ? tl.optJSONArray("captionTracks") : null;
                    if (tracks != null && tracks.length() > 0) {
                        String capUrl = tracks.getJSONObject(0).optString("baseUrl", "");
                        for (int i = 0; i < tracks.length(); i++) {
                            String lc = tracks.getJSONObject(i).optString("languageCode", "");
                            if (lc.startsWith("en") || lc.startsWith("hi")) {
                                capUrl = tracks.getJSONObject(i).optString("baseUrl", capUrl);
                                break;
                            }
                        }
                        if (!capUrl.isEmpty()) {
                            HttpJson.Resp cr = HttpJson.get(capUrl, wh, Math.min(timeoutMs, 5500));
                            if (cr.ok && cr.body != null) transcript = formatTranscriptXml(cr.body, 4500);
                        }
                    }
                }

                StringBuilder sb = new StringBuilder();
                sb.append("YouTube Video (").append(vid).append("): ").append(title.isEmpty() ? watchUrl : title).append("\n");
                sb.append("Channel: ").append(author.isEmpty() ? "Unknown" : author)
                        .append(" | Duration: ").append(durSec).append("s\n");
                if (!desc.isEmpty()) sb.append("\nDescription:\n").append(desc).append("\n");
                if (!transcript.isEmpty()) sb.append("\nCaptions / Transcript:\n").append(transcript).append("\n");

                String summary = sb.toString();
                if (summary.length() > 6000) summary = summary.substring(0, 6000);
                out.put("success", !title.isEmpty() || !desc.isEmpty() || !transcript.isEmpty())
                        .put("kind", "youtube")
                        .put("url", watchUrl)
                        .put("title", title.isEmpty() ? watchUrl : title)
                        .put("author", author)
                        .put("durationSec", durSec)
                        .put("thumbnailUrl", thumb)
                        .put("summary", summary)
                        .put("message", summary);
                return out;
            }

            HttpJson.Resp hr = HttpJson.get(targetUrl, wh, timeoutMs);
            if (!hr.ok || hr.body == null) {
                return out.put("success", false).put("error", hr.error != null ? hr.error : ("HTTP " + hr.code));
            }
            String raw = hr.body;
            String title = targetUrl;
            Matcher tm = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(raw);
            if (tm.find()) title = unescapeHtml(tm.group(1));

            String metaDesc = "";
            Matcher md = Pattern.compile("<meta\\b[^>]*name=[\"'](?:description|theme-color)[\"'][^>]*content=[\"']([^\"']*)[\"']", Pattern.CASE_INSENSITIVE).matcher(raw);
            if (md.find()) metaDesc = unescapeHtml(md.group(1));

            String ogTitle = extractMetaProperty(raw, "og:title");
            if (ogTitle.isEmpty()) ogTitle = extractMetaProperty(raw, "twitter:title");
            String ogDesc = extractMetaProperty(raw, "og:description");
            if (ogDesc.isEmpty()) ogDesc = extractMetaProperty(raw, "twitter:description");
            String ogImage = extractMetaProperty(raw, "og:image");
            String ogVideo = extractMetaProperty(raw, "og:video");
            if (!ogTitle.isEmpty() && (title.equals(targetUrl) || title.toLowerCase(Locale.US).contains("instagram"))) {
                title = ogTitle;
            }
            if (metaDesc.isEmpty() && !ogDesc.isEmpty()) metaDesc = ogDesc;

            List<String> headings = new ArrayList<>();
            Matcher hm = Pattern.compile("<(h[1-3])\\b[^>]*>(.*?)</\\1>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(raw);
            while (hm.find() && headings.size() < 12) {
                String t = unescapeHtml(hm.group(2).replaceAll("<[^>]+>", " "));
                if (!t.isEmpty()) headings.add(hm.group(1).toUpperCase(Locale.US) + ": " + (t.length() > 90 ? t.substring(0, 90) : t));
            }

            List<String> colors = new ArrayList<>();
            Set<String> seenCols = new HashSet<>();
            Matcher cm = Pattern.compile("#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{3})\\b")
                    .matcher(raw.length() > 50000 ? raw.substring(0, 50000) : raw);
            while (cm.find() && colors.size() < 10) {
                String col = cm.group(0).toLowerCase(Locale.US);
                if (seenCols.add(col)) colors.add(col);
            }

            String cleaned = unescapeHtml(raw.replaceAll("(?is)<(script|style|noscript)[^>]*>.*?</\\1>", " ")
                    .replaceAll("<[^>]+>", " "));
            if (cleaned.length() > 3600) cleaned = cleaned.substring(0, 3600);
            String summary = "Website: " + title + "\nURL: " + targetUrl
                    + (metaDesc.isEmpty() ? "" : ("\nDescription / Caption: " + metaDesc))
                    + (ogVideo.isEmpty() ? "" : ("\nMedia Stream: " + ogVideo))
                    + (colors.isEmpty() ? "" : ("\nColors: " + colors))
                    + (headings.isEmpty() ? "" : ("\nHeadings: " + headings))
                    + "\n\nContent:\n" + cleaned;
            out.put("success", true)
                    .put("kind", targetUrl.contains("instagram.com") ? "instagram_reel" : "website")
                    .put("url", targetUrl)
                    .put("title", title)
                    .put("thumbnailUrl", ogImage)
                    .put("ogVideoUrl", ogVideo)
                    .put("summary", summary)
                    .put("message", summary);
        } catch (Exception e) {
            try { out.put("success", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
        }
        return out;
    }

    private static String extractMetaProperty(String html, String prop) {
        if (html == null || prop == null) return "";
        String p = Pattern.quote(prop);
        Matcher m1 = Pattern.compile("<meta\\b[^>]*?(?:property|name)=[\"']" + p + "[\"'][^>]*?content=[\"']([^\"']*)[\"']", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(html);
        if (m1.find()) return unescapeHtml(m1.group(1));
        Matcher m2 = Pattern.compile("<meta\\b[^>]*?content=[\"']([^\"']*)[\"'][^>]*?(?:property|name)=[\"']" + p + "[\"']", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(html);
        if (m2.find()) return unescapeHtml(m2.group(1));
        return "";
    }

    public static PendingAttachment inspectPickedUri(Context ctx, Uri uri) {
        PendingAttachment att = new PendingAttachment();
        if (ctx == null || uri == null) return att;
        try {
            att.mime = ctx.getContentResolver().getType(uri);
            if (att.mime == null) att.mime = "application/octet-stream";
            try (Cursor c = ctx.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String n = c.getString(0);
                    if (n != null && !n.trim().isEmpty()) att.name = n.trim();
                    att.sizeBytes = Math.max(0L, c.getLong(1));
                }
            } catch (Exception ignored) {}
            if (att.name.isEmpty()) {
                String seg = uri.getLastPathSegment();
                att.name = (seg != null && !seg.isEmpty()) ? seg : "attachment";
            }
            String lowName = att.name.toLowerCase(Locale.US);
            if (att.mime.startsWith("video/") || lowName.endsWith(".mp4") || lowName.endsWith(".webm") || lowName.endsWith(".mkv") || lowName.endsWith(".mov")) {
                att.kind = "video";
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(ctx, uri);
                    String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    String wStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                    String hStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                    if (durStr != null) att.durationMs = Long.parseLong(durStr);
                    if (wStr != null) att.width = Integer.parseInt(wStr);
                    if (hStr != null) att.height = Integer.parseInt(hStr);
                    long durUs = Math.max(1_000_000L, att.durationMs * 1000L);
                    double[] pcts = {0.12, 0.38, 0.65, 0.88};
                    for (double p : pcts) {
                        Bitmap bmp = mmr.getFrameAtTime((long) (durUs * p), MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                        if (bmp != null) {
                            byte[] jpg = compressScaledJpeg(bmp, 640, 72);
                            bmp.recycle();
                            if (jpg != null) att.frames.add(jpg);
                        }
                    }
                } finally {
                    try { mmr.release(); } catch (Exception ignored) {}
                }
            } else if (att.mime.startsWith("image/") || lowName.endsWith(".jpg") || lowName.endsWith(".jpeg") || lowName.endsWith(".png") || lowName.endsWith(".webp")) {
                att.kind = "image";
                try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
                    Bitmap bmp = BitmapFactory.decodeStream(is);
                    if (bmp != null) {
                        att.width = bmp.getWidth();
                        att.height = bmp.getHeight();
                        byte[] jpg = compressScaledJpeg(bmp, 960, 78);
                        bmp.recycle();
                        if (jpg != null) att.frames.add(jpg);
                    }
                }
            } else {
                att.kind = "file";
                if (att.sizeBytes <= 65536L) {
                    try (InputStream is = ctx.getContentResolver().openInputStream(uri); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                        byte[] buf = new byte[4096];
                        int r;
                        int total = 0;
                        while (is != null && (r = is.read(buf)) != -1) {
                            total += r;
                            if (total > 65536) break;
                            bos.write(buf, 0, r);
                        }
                        byte[] bytes = bos.toByteArray();
                        boolean hasNull = false;
                        for (int i = 0; i < Math.min(bytes.length, 512); i++) {
                            if (bytes[i] == 0) { hasNull = true; break; }
                        }
                        if (!hasNull) {
                            String txt = new String(bytes, StandardCharsets.UTF_8).trim();
                            att.textPreview = txt.length() > 4000 ? txt.substring(0, 4000) : txt;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return att;
    }

    private static byte[] compressScaledJpeg(Bitmap bmp, int maxDim, int quality) {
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

    public static String enrichChatPrompt(String userMsg, List<byte[]> outVisionImages) {
        String base = userMsg == null ? "" : userMsg.trim();
        StringBuilder extra = new StringBuilder();
        PendingAttachment att = consumePendingAttachment();
        if (att != null) {
            extra.append("\n\n[Attached ").append(att.kind.toUpperCase(Locale.US))
                    .append(": ").append(att.name)
                    .append(" | mime=").append(att.mime);
            if (att.durationMs > 0) extra.append(" | duration=").append(Math.max(1, Math.round(att.durationMs / 1000.0))).append("s");
            if (att.width > 0 && att.height > 0) extra.append(" | res=").append(att.width).append("x").append(att.height)
                    .append(att.height > att.width ? " (9:16 Portrait)" : " (16:9 Landscape)");
            if (att.frames != null && !att.frames.isEmpty()) {
                extra.append(" | ").append(att.frames.size()).append(" keyframe image(s) attached for visual inspection");
                if (outVisionImages != null) outVisionImages.addAll(att.frames);
            }
            extra.append("]");
            if (att.textPreview != null && !att.textPreview.isEmpty()) {
                extra.append("\n[File Content]:\n").append(att.textPreview);
            }
        }

        if (base.contains("http://") || base.contains("https://")) {
            Set<String> seen = new HashSet<>();
            Matcher m = Pattern.compile("https?://[^\\s<>\"')\\]}]+").matcher(base);
            while (m.find() && seen.size() < 2) {
                String u = m.group(0).replaceAll("[.,;:!?]+$", "");
                if (u.contains("127.0.0.1") || u.contains("localhost") || !seen.add(u)) continue;
                JSONObject res = analyzeUrlSmart(u, 6500);
                if (res.optBoolean("success", false) && !res.optString("summary", "").isEmpty()) {
                    extra.append("\n\n[Auto-Analyzed Link (").append(res.optString("kind", "web")).append("): ")
                            .append(u).append("]\n").append(res.optString("summary", ""));
                    String thumb = res.optString("thumbnailUrl", "");
                    if (!thumb.isEmpty() && outVisionImages != null && outVisionImages.isEmpty()) {
                        byte[] jpg = fetchTinyImageBytes(thumb, 4000);
                        if (jpg != null) outVisionImages.add(jpg);
                    }
                }
            }
        }

        return extra.length() == 0 ? base : (base + extra);
    }
}
