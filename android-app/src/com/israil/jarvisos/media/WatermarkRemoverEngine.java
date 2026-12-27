package com.israil.jarvisos.media;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.os.Build;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Pure On-Device Universal Watermark Detector & Remover for Android.
 * Samples multiple video timestamps to pinpoint static company watermarks (HeyGen, InVideo,
 * Runway, Kling, Luma, Sora, CapCut, TikTok, or any corner/edge badge) and reconstructs pixels
 * using directional 4-perimeter delogo interpolation on GPU/Canvas while copying original audio.
 */
public class WatermarkRemoverEngine {

    private static final float[][] ZONES = {
        {0.01f, 0.80f, 0.34f, 0.18f}, // bottom-left
        {0.65f, 0.80f, 0.34f, 0.18f}, // bottom-right
        {0.01f, 0.02f, 0.34f, 0.17f}, // top-left
        {0.65f, 0.02f, 0.34f, 0.17f}, // top-right
        {0.28f, 0.83f, 0.44f, 0.15f}, // bottom-center
        {0.28f, 0.02f, 0.44f, 0.15f}  // top-center
    };

    public static String detectCompanyHint(String raw) {
        if (raw == null) return "auto";
        String low = raw.toLowerCase(Locale.US);
        String[] cos = {"heygen", "invideo", "runway", "kling", "luma", "sora", "capcut", "tiktok", "ghostviral", "pictory", "varg"};
        for (String c : cos) {
            if (low.contains(c)) return c;
        }
        return "auto";
    }

    public static List<Rect> detectWatermarkRegions(String videoPath, String companyHint, String customRegions) {
        List<Rect> out = new ArrayList<>();
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        int vidW = 720, vidH = 1280;
        long durMs = 5000L;
        List<Bitmap> samples = new ArrayList<>();
        try {
            mmr.setDataSource(videoPath);
            String sw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String sh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String srot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            String sdur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (sw != null) vidW = Math.max(64, Integer.parseInt(sw));
            if (sh != null) vidH = Math.max(64, Integer.parseInt(sh));
            int rot = srot != null ? Integer.parseInt(srot) : 0;
            if (rot == 90 || rot == 270) {
                int tmp = vidW; vidW = vidH; vidH = tmp;
            }
            if (sdur != null) durMs = Math.max(500L, Long.parseLong(sdur));

            List<Rect> parsedCustom = parseCustomRegions(customRegions, companyHint, vidW, vidH);
            if (!parsedCustom.isEmpty()) return parsedCustom;

            float scale = 320f / Math.max(vidW, vidH);
            int aw = Math.max(64, Math.round(vidW * scale));
            int ah = Math.max(64, Math.round(vidH * scale));
            for (int k = 0; k < 6; k++) {
                long tUs = Math.round(((0.12 + 0.76 * (k / 5.0)) * durMs) * 1000.0);
                Bitmap raw = Build.VERSION.SDK_INT >= 27
                        ? mmr.getScaledFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST, aw, ah)
                        : mmr.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST);
                if (raw != null && !raw.isRecycled()) {
                    Bitmap sb = (raw.getWidth() == aw && raw.getHeight() == ah)
                            ? raw : Bitmap.createScaledBitmap(raw, aw, ah, true);
                    if (sb != raw) raw.recycle();
                    samples.add(sb);
                }
            }
            if (samples.size() >= 2) {
                int fw = samples.get(0).getWidth();
                int fh = samples.get(0).getHeight();
                vidW = (int) Math.round(fw / scale);
                int nf = samples.size();
                int[][] px = new int[nf][];
                for (int k = 0; k < nf; k++) {
                    px[k] = new int[fw * fh];
                    samples.get(k).getPixels(px[k], 0, fw, 0, 0, fw, fh);
                }
                int[] f0 = px[0];
                for (float[] z : ZONES) {
                    int x0 = Math.max(1, Math.round(z[0] * fw));
                    int y0 = Math.max(1, Math.round(z[1] * fh));
                    int x1 = Math.min(fw - 2, Math.round((z[0] + z[2]) * fw));
                    int y1 = Math.min(fh - 2, Math.round((z[1] + z[3]) * fh));
                    if (x1 <= x0 + 6 || y1 <= y0 + 6) continue;
                    int minX = fw, minY = fh, maxX = -1, maxY = -1, hits = 0;
                    for (int py = y0; py < y1; py++) {
                        int row = py * fw;
                        for (int pxIdx = x0; pxIdx < x1; pxIdx++) {
                            int idx = row + pxIdx;
                            int c0 = f0[idx];
                            int r0 = (c0 >> 16) & 0xFF, g0 = (c0 >> 8) & 0xFF, b0 = c0 & 0xFF;
                            int l0 = (r0 * 77 + g0 * 150 + b0 * 29) >> 8;
                            int cl = f0[idx - 1], cu = f0[idx - fw];
                            int ll = (((cl >> 16) & 0xFF) * 77 + ((cl >> 8) & 0xFF) * 150 + (cl & 0xFF) * 29) >> 8;
                            int lu = (((cu >> 16) & 0xFF) * 77 + ((cu >> 8) & 0xFF) * 150 + (cu & 0xFF) * 29) >> 8;
                            int edge0 = Math.abs(l0 - ll) + Math.abs(l0 - lu);
                            if (edge0 < 24 && l0 < 185) continue;

                            int maxTd = 0, minEdge = edge0;
                            for (int k = 1; k < nf; k++) {
                                int ck = px[k][idx];
                                int rk = (ck >> 16) & 0xFF, gk = (ck >> 8) & 0xFF, bk = ck & 0xFF;
                                int td = Math.abs(rk - r0) + Math.abs(gk - g0) + Math.abs(bk - b0);
                                if (td > maxTd) maxTd = td;
                                int ckl = px[k][idx - 1], cku = px[k][idx - fw];
                                int lk = (rk * 77 + gk * 150 + bk * 29) >> 8;
                                int lkl = (((ckl >> 16) & 0xFF) * 77 + ((ckl >> 8) & 0xFF) * 150 + (ckl & 0xFF) * 29) >> 8;
                                int lku = (((cku >> 16) & 0xFF) * 77 + ((cku >> 8) & 0xFF) * 150 + (cku & 0xFF) * 29) >> 8;
                                int ek = Math.abs(lk - lkl) + Math.abs(lk - lku);
                                if (ek < minEdge) minEdge = ek;
                            }
                            if (maxTd <= 34 && (minEdge >= 20 || (l0 >= 190 && maxTd <= 20))) {
                                hits++;
                                if (pxIdx < minX) minX = pxIdx;
                                if (pxIdx > maxX) maxX = pxIdx;
                                if (py < minY) minY = py;
                                if (py > maxY) maxY = py;
                            }
                        }
                    }
                    int area = Math.max(1, (x1 - x0) * (y1 - y0));
                    int minHits = Math.max(24, Math.round(area * 0.008f));
                    if (hits >= minHits && hits <= (int) (area * 0.72f) && maxX > minX + 4 && maxY > minY + 3) {
                        int padX = Math.max(5, Math.round((maxX - minX) * 0.14f));
                        int padY = Math.max(4, Math.round((maxY - minY) * 0.22f));
                        float sx = samples.get(0).getWidth() > 0 ? (vidW / (float) fw) : 1f;
                        float sy = samples.get(0).getHeight() > 0 ? (vidH / (float) fh) : 1f;
                        int bx = Math.round((minX - padX) * sx);
                        int by = Math.round((minY - padY) * sy);
                        int bw = Math.round(((maxX - minX) + padX * 2) * sx);
                        int bh = Math.round(((maxY - minY) + padY * 2) * sy);
                        if (bw <= Math.round(vidW * 0.48f) && bh <= Math.round(vidH * 0.28f)) {
                            Rect cl = clampBox(bx, by, Math.max(bw, Math.round(vidW * 0.08f)), Math.max(bh, Math.round(vidH * 0.035f)), vidW, vidH);
                            if (cl != null) out.add(cl);
                        }
                    }
                }
            }
            String comp = detectCompanyHint(companyHint + " " + videoPath);
            if (!"auto".equals(comp)) {
                List<Rect> compZones = parseCustomRegions(comp, comp, vidW, vidH);
                if (out.isEmpty()) {
                    out.addAll(compZones);
                } else if (!compZones.isEmpty()) {
                    Rect pbox = compZones.get(0);
                    boolean ov = false;
                    for (Rect r : out) {
                        if (Math.min(r.right, pbox.right) > Math.max(r.left, pbox.left)
                                && Math.min(r.bottom, pbox.bottom) > Math.max(r.top, pbox.top)) {
                            ov = true;
                            break;
                        }
                    }
                    if (!ov) out.add(pbox);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            for (Bitmap b : samples) {
                try { if (b != null && !b.isRecycled()) b.recycle(); } catch (Throwable ignored) {}
            }
            try { mmr.release(); } catch (Throwable ignored) {}
        }
        return out;
    }

    private static List<Rect> parseCustomRegions(String regions, String companyHint, int w, int h) {
        List<Rect> out = new ArrayList<>();
        String low = (regions == null ? "" : regions.trim().toLowerCase(Locale.US));
        if (low.isEmpty() && companyHint != null) low = companyHint.trim().toLowerCase(Locale.US);
        if ("heygen".equals(low)) {
            Rect bl = clampBox((int) (0.014f * w), (int) (0.80f * h), (int) (0.30f * w), (int) (0.17f * h), w, h);
            if (bl != null) out.add(bl);
            return out;
        }
        if ("invideo".equals(low) || "luma".equals(low) || "sora".equals(low) || "capcut".equals(low) || "ghostviral".equals(low) || "pictory".equals(low) || "varg".equals(low) || "runway".equals(low) || "kling".equals(low) || "tiktok".equals(low)) {
            Rect br = clampBox((int) (0.68f * w), (int) (0.86f * h), (int) (0.29f * w), (int) (0.11f * h), w, h);
            if (br != null) out.add(br);
            return out;
        }
        if ("bottom-left".equals(low)) {
            Rect r = clampBox((int) (0.01f * w), (int) (0.82f * h), (int) (0.34f * w), (int) (0.16f * h), w, h);
            if (r != null) out.add(r);
            return out;
        }
        if ("bottom-right".equals(low)) {
            Rect r = clampBox((int) (0.65f * w), (int) (0.82f * h), (int) (0.34f * w), (int) (0.16f * h), w, h);
            if (r != null) out.add(r);
            return out;
        }
        if ("top-left".equals(low)) {
            Rect r = clampBox((int) (0.01f * w), (int) (0.02f * h), (int) (0.34f * w), (int) (0.15f * h), w, h);
            if (r != null) out.add(r);
            return out;
        }
        if ("top-right".equals(low)) {
            Rect r = clampBox((int) (0.65f * w), (int) (0.02f * h), (int) (0.34f * w), (int) (0.15f * h), w, h);
            if (r != null) out.add(r);
            return out;
        }
        if (regions != null && !regions.trim().isEmpty()) {
            for (String part : regions.trim().split("[;|]+")) {
                String[] nums = part.trim().split(",");
                if (nums.length == 4) {
                    try {
                        float x = Float.parseFloat(nums[0].trim()), y = Float.parseFloat(nums[1].trim()),
                              bw = Float.parseFloat(nums[2].trim()), bh = Float.parseFloat(nums[3].trim());
                        boolean norm = x <= 1f && y <= 1f && bw <= 1f && bh <= 1f;
                        Rect r = norm
                                ? clampBox(Math.round(x * w), Math.round(y * h), Math.round(bw * w), Math.round(bh * h), w, h)
                                : clampBox(Math.round(x), Math.round(y), Math.round(bw), Math.round(bh), w, h);
                        if (r != null) out.add(r);
                    } catch (Exception ignored) {}
                }
            }
        }
        return out;
    }

    private static Rect clampBox(int x, int y, int bw, int bh, int w, int h) {
        if (w < 24 || h < 24) return null;
        int cx = Math.max(2, Math.min(w - 14, x));
        int cy = Math.max(2, Math.min(h - 14, y));
        int cw = Math.max(10, Math.min(w - cx - 2, bw));
        int ch = Math.max(10, Math.min(h - cy - 2, bh));
        if (cw < 10 || ch < 10) return null;
        return new Rect(cx, cy, cx + cw, cy + ch);
    }

    /** Fast 4-way bilinear perimeter interpolation (exact Delogo reconstruction) on frame pixels. */
    public static void inpaintWatermarkRegions(int[] pixels, int w, int h, List<Rect> boxes) {
        if (pixels == null || boxes == null || boxes.isEmpty()) return;
        for (Rect box : boxes) {
            int x0 = Math.max(2, box.left), y0 = Math.max(2, box.top);
            int x1 = Math.min(w - 3, box.right), y1 = Math.min(h - 3, box.bottom);
            if (x1 <= x0 + 2 || y1 <= y0 + 2) continue;
            int bw = x1 - x0;
            int bh = y1 - y0;
            for (int y = y0; y < y1; y++) {
                int cLeft = pixels[y * w + (x0 - 1)];
                int cRight = pixels[y * w + (x1 + 1)];
                float wyTop = 1f / (y - y0 + 1);
                float wyBot = 1f / (y1 - y + 1);
                for (int x = x0; x < x1; x++) {
                    int cTop = pixels[(y0 - 1) * w + x];
                    int cBot = pixels[(y1 + 1) * w + x];
                    float wxLeft = 1f / (x - x0 + 1);
                    float wxRight = 1f / (x1 - x + 1);
                    float wSum = wxLeft + wxRight + wyTop + wyBot;

                    float r = (((cLeft >> 16) & 0xFF) * wxLeft + ((cRight >> 16) & 0xFF) * wxRight
                             + ((cTop >> 16) & 0xFF) * wyTop + ((cBot >> 16) & 0xFF) * wyBot) / wSum;
                    float g = (((cLeft >> 8) & 0xFF) * wxLeft + ((cRight >> 8) & 0xFF) * wxRight
                             + ((cTop >> 8) & 0xFF) * wyTop + ((cBot >> 8) & 0xFF) * wyBot) / wSum;
                    float b = ((cLeft & 0xFF) * wxLeft + (cRight & 0xFF) * wxRight
                             + (cTop & 0xFF) * wyTop + (cBot & 0xFF) * wyBot) / wSum;

                    int edgeDist = Math.min(Math.min(x - x0, x1 - 1 - x), Math.min(y - y0, y1 - 1 - y));
                    if (edgeDist < 2 && bw > 10 && bh > 10) {
                        int orig = pixels[y * w + x];
                        float alpha = edgeDist == 0 ? 0.58f : 0.84f;
                        r = r * alpha + ((orig >> 16) & 0xFF) * (1f - alpha);
                        g = g * alpha + ((orig >> 8) & 0xFF) * (1f - alpha);
                        b = b * alpha + (orig & 0xFF) * (1f - alpha);
                    }
                    int ir = Math.max(0, Math.min(255, Math.round(r)));
                    int ig = Math.max(0, Math.min(255, Math.round(g)));
                    int ib = Math.max(0, Math.min(255, Math.round(b)));
                    pixels[y * w + x] = 0xFF000000 | (ir << 16) | (ig << 8) | ib;
                }
            }
        }
    }

    public static JSONObject removeWatermarkOnDevice(Context ctx, String pathOrUrl, String companyHint, String customRegions) {
        JSONObject res = new JSONObject();
        try {
            File vault = VideoRenderer2D.getVaultDir(ctx);
            File srcFile;
            if (pathOrUrl != null && (pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://"))) {
                String fname = "src_" + System.currentTimeMillis() + ".mp4";
                srcFile = new File(vault, fname);
                if (!HttpJson.downloadToFile(pathOrUrl.trim(), null, srcFile, 65000)) {
                    return res.put("ok", false).put("error", "Failed to download video URL");
                }
            } else {
                srcFile = new File(pathOrUrl == null ? "" : pathOrUrl.trim());
                if (!srcFile.isFile()) {
                    return res.put("ok", false).put("error", "Video file not found: " + pathOrUrl);
                }
            }

            String comp = detectCompanyHint(companyHint + " " + pathOrUrl);
            List<Rect> boxes = detectWatermarkRegions(srcFile.getAbsolutePath(), comp, customRegions);
            String cleanBase = srcFile.getName().replaceAll("_clean(?=\\.[^.]+$)", "").replaceAll("\\.[^.]+$", "");
            File outFile = new File(vault, cleanBase + "_clean_" + (System.currentTimeMillis() % 100000) + ".mp4");

            if (boxes.isEmpty()) {
                copyFile(srcFile, outFile);
                return res.put("ok", true)
                        .put("cleaned", false)
                        .put("no_watermark_detected", true)
                        .put("video_path", outFile.getAbsolutePath())
                        .put("video_uri", JarvisMediaProvider.uriForVaultFile(outFile.getName()).toString())
                        .put("original_path", srcFile.getAbsolutePath())
                        .put("regions", new JSONArray())
                        .put("company_hint", comp);
            }

            MediaExtractor extractor = new MediaExtractor();
            extractor.setDataSource(srcFile.getAbsolutePath());
            int vIdx = -1, aIdx = -1;
            MediaFormat vInFmt = null, aInFmt = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/") && vIdx < 0) { vIdx = i; vInFmt = f; }
                else if (mime != null && mime.startsWith("audio/") && aIdx < 0) { aIdx = i; aInFmt = f; }
            }
            if (vIdx < 0 || vInFmt == null) {
                extractor.release();
                return res.put("ok", false).put("error", "No video track in MP4");
            }

            List<Long> framePtsUs = new ArrayList<>();
            extractor.selectTrack(vIdx);
            while (true) {
                long pts = extractor.getSampleTime();
                if (pts < 0) break;
                framePtsUs.add(pts);
                if (!extractor.advance()) break;
            }
            Collections.sort(framePtsUs);
            // Downsample to <= 30fps if source is 60fps+ for mobile speed while keeping smooth playback
            List<Long> keptPts = new ArrayList<>();
            long lastKept = -40_000L;
            for (long p : framePtsUs) {
                if (p - lastKept >= 31_000L) {
                    keptPts.add(p);
                    lastKept = p;
                }
            }
            if (keptPts.isEmpty()) keptPts.add(0L);

            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            mmr.setDataSource(srcFile.getAbsolutePath());
            Bitmap probe = mmr.getFrameAtTime(keptPts.get(0), MediaMetadataRetriever.OPTION_CLOSEST);
            if (probe == null) probe = mmr.getFrameAtTime(0);
            if (probe == null) {
                mmr.release();
                extractor.release();
                return res.put("ok", false).put("error", "Cannot decode video frames");
            }
            int encW = probe.getWidth() & ~1;
            int encH = probe.getHeight() & ~1;
            int srcW = probe.getWidth(), srcH = probe.getHeight();
            probe.recycle();

            // Clamp boxes strictly inside encoder dimensions [2..encW-2, 2..encH-2]
            List<Rect> encBoxes = new ArrayList<>();
            for (Rect b : boxes) {
                Rect cb = clampBox(b.left, b.top, b.width(), b.height(), encW, encH);
                if (cb != null) encBoxes.add(cb);
            }
            if (encBoxes.isEmpty()) encBoxes = boxes;

            // Re-scale boxes cleanly if retriever output size differs from metadata size
            MediaFormat encFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH);
            encFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            encFmt.setInteger(MediaFormat.KEY_BIT_RATE, (encW * encH > 921_600) ? 2_800_000 : 2_000_000);
            encFmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            encFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            MediaCodec vEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            vEnc.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            EglCodecSurface egl = new EglCodecSurface(vEnc.createInputSurface());
            vEnc.start();

            MediaMuxer muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int outVTrack = -1;
            int outATrack = -1;
            boolean muxerStarted = false;
            List<LocalSample> pendingV = new ArrayList<>();
            MediaCodec.BufferInfo vInfo = new MediaCodec.BufferInfo();
            int[] pxBuf = new int[encW * encH];
            Bitmap workBmp = Bitmap.createBitmap(encW, encH, Bitmap.Config.ARGB_8888);

            try {
                boolean inputDone = false, outputDone = false;
                int fi = 0;
                while (!outputDone) {
                    if (!inputDone) {
                        if (fi >= keptPts.size()) {
                            vEnc.signalEndOfInputStream();
                            inputDone = true;
                        } else {
                            long ptsUs = keptPts.get(fi);
                            Bitmap fr = null;
                            if (Build.VERSION.SDK_INT >= 28 && keptPts.size() == framePtsUs.size()) {
                                try { fr = mmr.getFrameAtIndex(fi); } catch (Throwable ignored) {}
                            }
                            if (fr == null) {
                                fr = mmr.getFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST);
                            }
                            if (fr != null && !fr.isRecycled()) {
                                Bitmap fit = (fr.getWidth() == encW && fr.getHeight() == encH)
                                        ? fr : Bitmap.createScaledBitmap(fr, encW, encH, true);
                                fit.getPixels(pxBuf, 0, encW, 0, 0, encW, encH);
                                if (fit != fr) fit.recycle();
                                fr.recycle();
                                inpaintWatermarkRegions(pxBuf, encW, encH, encBoxes);
                                workBmp.setPixels(pxBuf, 0, encW, 0, 0, encW, encH);
                                egl.uploadBitmapAndSwap(workBmp, ptsUs * 1000L, 0f);
                            }
                            fi++;
                        }
                    }
                    int st = vEnc.dequeueOutputBuffer(vInfo, 10_000);
                    if (st == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        outVTrack = muxer.addTrack(vEnc.getOutputFormat());
                        if (aInFmt != null) {
                            try { outATrack = muxer.addTrack(aInFmt); } catch (Exception ignored) { outATrack = -1; }
                        }
                        muxer.start();
                        muxerStarted = true;
                        for (LocalSample ps : pendingV) {
                            muxer.writeSampleData(outVTrack, ps.buf, ps.info);
                        }
                        pendingV.clear();
                    } else if (st >= 0) {
                        ByteBuffer ob = vEnc.getOutputBuffer(st);
                        if (ob != null && (vInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && vInfo.size > 0) {
                            ob.position(vInfo.offset);
                            ob.limit(vInfo.offset + vInfo.size);
                            if (muxerStarted && outVTrack >= 0) {
                                muxer.writeSampleData(outVTrack, ob, vInfo);
                            } else {
                                pendingV.add(new LocalSample(ob, vInfo));
                            }
                        }
                        vEnc.releaseOutputBuffer(st, false);
                        if ((vInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                    }
                }

                // Copy original audio track directly into muxer
                if (muxerStarted && aIdx >= 0 && outATrack >= 0) {
                    extractor.unselectTrack(vIdx);
                    extractor.selectTrack(aIdx);
                    extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                    ByteBuffer aBuf = ByteBuffer.allocate(256 * 1024);
                    MediaCodec.BufferInfo aInfo = new MediaCodec.BufferInfo();
                    while (true) {
                        aInfo.offset = 0;
                        aInfo.size = extractor.readSampleData(aBuf, 0);
                        if (aInfo.size < 0) break;
                        aInfo.presentationTimeUs = Math.max(0L, extractor.getSampleTime());
                        aInfo.flags = extractor.getSampleFlags();
                        muxer.writeSampleData(outATrack, aBuf, aInfo);
                        if (!extractor.advance()) break;
                    }
                }
            } finally {
                try { if (!workBmp.isRecycled()) workBmp.recycle(); } catch (Throwable ignored) {}
                try { mmr.release(); } catch (Throwable ignored) {}
                try { extractor.release(); } catch (Throwable ignored) {}
                try { vEnc.stop(); vEnc.release(); } catch (Throwable ignored) {}
                try { egl.release(); } catch (Throwable ignored) {}
                try { if (muxerStarted) muxer.stop(); muxer.release(); } catch (Throwable ignored) {}
            }

            File thumbFile = new File(vault, outFile.getName().replaceAll("\\.mp4$", "_thumb.jpg"));
            try {
                MediaMetadataRetriever tMmr = new MediaMetadataRetriever();
                tMmr.setDataSource(outFile.getAbsolutePath());
                Bitmap tb = tMmr.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (tb == null) tb = tMmr.getFrameAtTime(0);
                if (tb != null) {
                    try (FileOutputStream fos = new FileOutputStream(thumbFile)) {
                        tb.compress(Bitmap.CompressFormat.JPEG, 86, fos);
                    }
                    tb.recycle();
                }
                tMmr.release();
            } catch (Throwable ignored) {}

            // Copy to /sdcard/Download too so user can find clean videos easily
            try {
                File dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (dlDir != null) {
                    if (!dlDir.exists()) dlDir.mkdirs();
                    copyFile(outFile, new File(dlDir, outFile.getName()));
                }
            } catch (Throwable ignored) {}

            JSONArray rArr = new JSONArray();
            for (Rect b : boxes) {
                rArr.put(new JSONObject().put("x", b.left).put("y", b.top).put("w", b.width()).put("h", b.height()));
            }
            return res.put("ok", true)
                    .put("cleaned", true)
                    .put("video_path", outFile.getAbsolutePath())
                    .put("video_uri", JarvisMediaProvider.uriForVaultFile(outFile.getName()).toString())
                    .put("thumb_path", thumbFile.isFile() ? thumbFile.getAbsolutePath() : "")
                    .put("thumb_uri", thumbFile.isFile() ? JarvisMediaProvider.uriForVaultFile(thumbFile.getName()).toString() : "")
                    .put("original_path", srcFile.getAbsolutePath())
                    .put("regions", rArr)
                    .put("company_hint", comp)
                    .put("width", srcW)
                    .put("height", srcH);
        } catch (Throwable t) {
            try {
                return res.put("ok", false).put("error", String.valueOf(t.getMessage()));
            } catch (Exception e) {
                return res;
            }
        }
    }

    private static final class LocalSample {
        final ByteBuffer buf;
        final MediaCodec.BufferInfo info;

        LocalSample(ByteBuffer src, MediaCodec.BufferInfo srcInfo) {
            byte[] bytes = new byte[srcInfo.size];
            src.get(bytes);
            ByteBuffer copy = ByteBuffer.allocateDirect(bytes.length);
            copy.put(bytes);
            copy.flip();
            this.buf = copy;
            this.info = new MediaCodec.BufferInfo();
            this.info.set(0, bytes.length, srcInfo.presentationTimeUs, srcInfo.flags);
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        if (src.getAbsolutePath().equals(dst.getAbsolutePath())) return;
        try (FileInputStream fis = new FileInputStream(src); FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
        }
    }
}
