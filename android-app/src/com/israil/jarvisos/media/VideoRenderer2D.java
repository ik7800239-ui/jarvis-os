package com.israil.jarvisos.media;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Hardware-accelerated OpenGL ES 2.0 Surface H.264 + AAC MP4 renderer for JarvisOS Media.
 * Eliminates slow CPU YUV conversion loops and buffers early samples to prevent MediaMuxer deadlocks.
 */
public class VideoRenderer2D {

    public static final int FPS = 24;

    private static boolean isHighRamDevice(android.content.Context ctx) {
        if (ctx == null) return true;
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(android.content.Context.ACTIVITY_SERVICE);
            if (am != null) {
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                return mi.totalMem >= 3_500_000_000L;
            }
        } catch (Exception ignored) {}
        return true;
    }

    public interface ProgressListener {
        void onProgress(int percent, String stage);
    }

    public static class RenderResult {
        public File mp4File;
        public File thumbFile;
        public File threeHtmlFile;
        public Uri mediaStoreUri;
        public StoryScript script;
        public float durationSec;
    }

    private static final class PendingSample {
        final byte[] data;
        final MediaCodec.BufferInfo info;

        PendingSample(ByteBuffer src, MediaCodec.BufferInfo srcInfo) {
            this.data = new byte[srcInfo.size];
            src.position(srcInfo.offset);
            src.limit(srcInfo.offset + srcInfo.size);
            src.get(this.data);
            this.info = new MediaCodec.BufferInfo();
            this.info.set(0, srcInfo.size, srcInfo.presentationTimeUs, srcInfo.flags);
        }
    }

    public static File getVaultDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "media_vault");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static RenderResult render(Context ctx, MediaPrefsAdapter prefs, StoryScript script, ProgressListener cb) throws Exception {
        return render(ctx, prefs, script, null, null, cb);
    }

    public static RenderResult render(Context ctx, MediaPrefsAdapter prefs, StoryScript script, String songSourceOverride, String songNameOverride, ProgressListener cb) throws Exception {
        if (cb != null) cb.onProgress(5, "Synthesizing narration & 3D audio mix...");
        List<VoiceSynthEngine.SceneAudio> voiceScenes = VoiceSynthEngine.synthesizeScenes(ctx, prefs, script);
        short[] customMusic = null;
        String songSrc = (songSourceOverride != null) ? songSourceOverride : prefs.getSelectedSongSource();
        String songName = (songNameOverride != null && !songNameOverride.isEmpty()) ? songNameOverride : prefs.getSelectedSongName();
        if (songSrc != null && !songSrc.isEmpty()) {
            if (cb != null) cb.onProgress(10, "Mixing soundtrack: " + songName);
            customMusic = MusicCatalog.loadTrackAs44kMono(ctx, songSrc, Math.max(script.durationSec + 8, 65));
        }
        float[] sceneWeights = new float[script.scenes.size()];
        java.util.List<String> sceneRecipes = new java.util.ArrayList<>();
        java.util.Set<String> usedR = new java.util.HashSet<>();
        String prevR = "";
        int scN = script.scenes.size();
        for (int i = 0; i < scN; i++) {
            StoryScript.Scene sc = script.scenes.get(i);
            sceneWeights[i] = sc.durationWeight;
            String rec = HtmlMotionRenderer.resolveRecipe(script, sc, i, scN, 7, prevR, usedR);
            prevR = rec;
            usedR.add(rec);
            sceneRecipes.add(rec);
        }
        AudioMixer.TimelineAudio audio = AudioMixer.buildTimeline(voiceScenes, script.bgmMood, script.durationSec, FPS, customMusic, sceneWeights, sceneRecipes);

        boolean hdDevice = isHighRamDevice(ctx);
        int width = (script.aspectMode == 0) ? (hdDevice ? 1080 : 720) : (hdDevice ? 1920 : 1280);
        int height = (script.aspectMode == 0) ? (hdDevice ? 1920 : 1280) : (hdDevice ? 1080 : 720);
        int renderFps = hdDevice ? 30 : FPS;
        int totalFrames = Math.max(1, (int) Math.ceil(audio.totalDurationSec * renderFps));

        VideoProviderEngine.PreparedMedia preparedMedia = VideoProviderEngine.prepareForRender(
            ctx, prefs, script, width, height, msg -> {
                if (cb != null) cb.onProgress(12, msg);
            }
        );

        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File vault = getVaultDir(ctx);
        File outMp4 = new File(vault, "jarvis_vid_" + stamp + ".mp4");
        File outThumb = new File(vault, "jarvis_vid_" + stamp + ".png");

        if (cb != null) cb.onProgress(16, "Generating 3D cover thumbnail...");
        SceneEngine2D sceneEngine = new SceneEngine2D();
        Bitmap thumbBmp = sceneEngine.renderThumbnail(script, preparedMedia.backdropFor(0, 0.3f));
        try (FileOutputStream fos = new FileOutputStream(outThumb)) {
            thumbBmp.compress(Bitmap.CompressFormat.PNG, 95, fos);
        }
        thumbBmp.recycle();

        if (cb != null) cb.onProgress(22, "Rendering with " + preparedMedia.providerLabel + "...");

        HtmlMotionRenderer htmlRenderer = null;
        File exportedThreeHtml = null;
        boolean htmlActive = false;
        boolean isThree3d = "threejs_3d".equals(preparedMedia.providerUsed);
        if (isThree3d || "html_motion".equals(preparedMedia.providerUsed)) {
            String htmlDoc = isThree3d
                    ? HtmlMotionRenderer.buildThreeJsHybridHtml(
                            script, width, height, audio.totalDurationSec,
                            audio.sceneStartSec, audio.sceneDurSec, audio.timelineWords,
                            preparedMedia.hasBackdrops, preparedMedia.sceneStickerUrls)
                    : HtmlMotionRenderer.buildMotionHtml(
                            script, width, height, audio.totalDurationSec,
                            audio.sceneStartSec, audio.sceneDurSec, audio.timelineWords,
                            preparedMedia.hasBackdrops, preparedMedia.sceneStickerUrls);
            if (!htmlDoc.isEmpty()) {
                File outHtmlFile = new File(vault, "jarvis_vid_" + stamp + (isThree3d ? ".3d.html" : ".motion.html"));
                HtmlMotionRenderer.exportHtmlFile(outHtmlFile, htmlDoc);
                if (isThree3d) exportedThreeHtml = outHtmlFile;
                htmlRenderer = new HtmlMotionRenderer();
                htmlActive = htmlRenderer.prepare(ctx, width, height, htmlDoc, preparedMedia.hasBackdrops, isThree3d);
            }
        }

        MediaFormat videoFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        videoFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        int targetBitrate = (width * height >= 2_000_000) ? 4_200_000 : ((width * height > 921_600) ? 2_800_000 : 2_200_000);
        videoFmt.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate);
        try {
            videoFmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        } catch (Throwable ignored) {}
        videoFmt.setInteger(MediaFormat.KEY_FRAME_RATE, renderFps);
        videoFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        MediaCodec vEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        vEnc.configure(videoFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        EglCodecSurface eglInput = new EglCodecSurface(vEnc.createInputSurface());
        vEnc.start();

        MediaCodec aEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        aEnc.configure(AudioMixer.createAacFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        aEnc.start();

        MediaMuxer muxer = new MediaMuxer(outMp4.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int vTrack = -1;
        int aTrack = -1;
        boolean muxerStarted = false;

        List<PendingSample> pendingVideo = new ArrayList<>();
        List<PendingSample> pendingAudio = new ArrayList<>();

        Bitmap frameBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(frameBmp);
        Bitmap prevSceneFrame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas prevCanvas = new Canvas(prevSceneFrame);
        boolean hasPrevSceneFrame = false;
        int lastSceneIdx = 0;

        try {
            MediaCodec.BufferInfo vInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo aInfo = new MediaCodec.BufferInfo();

            int aCursor = 0;
            boolean aInputDone = false;
            boolean aOutputDone = false;
            boolean vInputDone = false;
            boolean vOutputDone = false;
            int frameIdx = 0;

            while (!vOutputDone || !aOutputDone) {
                // 1. Render and push one 3D GPU frame per loop iteration with real scene-cut transition blending
                if (!vInputDone) {
                    if (frameIdx >= totalFrames) {
                        vEnc.signalEndOfInputStream();
                        vInputDone = true;
                    } else {
                        float tSec = frameIdx / (float) renderFps;
                        int sIdx = findSceneIndex(tSec, audio.sceneStartSec);
                        if (sIdx != lastSceneIdx && frameIdx > 0) {
                            prevCanvas.drawBitmap(frameBmp, 0, 0, null);
                            hasPrevSceneFrame = true;
                            lastSceneIdx = sIdx;
                        }
                        float sProg = Math.max(0f, Math.min(1f, (tSec - audio.sceneStartSec[sIdx]) / Math.max(0.1f, audio.sceneDurSec[sIdx])));
                        int energyIdx = Math.min(audio.frameEnergy.length - 1, Math.round(tSec * FPS));
                        float energy = audio.frameEnergy[Math.max(0, energyIdx)];

                        boolean renderedHtml = false;
                        if (htmlActive && htmlRenderer != null) {
                            if (preparedMedia.hasBackdrops) {
                                Bitmap bg = preparedMedia.backdropFor(sIdx, sProg);
                                drawKenBurnsBackdrop(canvas, bg, width, height, sProg);
                                canvas.drawColor(android.graphics.Color.argb(95, 4, 8, 20));
                            }
                            renderedHtml = htmlRenderer.renderFrame(canvas, tSec, energy, -1);
                        }
                        if (!renderedHtml) {
                            sceneEngine.drawFrame(
                                    canvas, width, height, script, sIdx, sProg, tSec, energy,
                                    preparedMedia.backdropFor(sIdx, sProg),
                                    (sIdx > 0 && hasPrevSceneFrame) ? prevSceneFrame : null,
                                    audio.timelineWords);
                        }
                        long ptsNs = (frameIdx * 1_000_000_000L) / renderFps;
                        eglInput.uploadBitmapAndSwap(frameBmp, ptsNs, energy);
                        frameIdx++;

                        if (cb != null && frameIdx % 10 == 0) {
                            int pct = 22 + (int) ((frameIdx / (float) totalFrames) * 68f);
                            cb.onProgress(pct, "Rendering Studio frame " + frameIdx + " / " + totalFrames);
                        }
                    }
                }

                // 2. Feed audio PCM samples
                if (!aInputDone) {
                    int aInIdx = aEnc.dequeueInputBuffer(2000);
                    if (aInIdx >= 0) {
                        ByteBuffer inBuf = aEnc.getInputBuffer(aInIdx);
                        inBuf.clear();
                        int maxShorts = inBuf.remaining() / 2;
                        int remain = audio.mixed44k.length - aCursor;
                        if (remain <= 0) {
                            long pts = (aCursor * 1_000_000L) / VoiceSynthEngine.TARGET_RATE;
                            aEnc.queueInputBuffer(aInIdx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            aInputDone = true;
                        } else {
                            int cnt = Math.min(maxShorts, remain);
                            long pts = (aCursor * 1_000_000L) / VoiceSynthEngine.TARGET_RATE;
                            inBuf.order(ByteOrder.LITTLE_ENDIAN);
                            for (int i = 0; i < cnt; i++) {
                                inBuf.putShort(audio.mixed44k[aCursor++]);
                            }
                            aEnc.queueInputBuffer(aInIdx, 0, cnt * 2, pts, 0);
                        }
                    }
                }

                // 3. Drain video encoder (never stalls waiting on audio format)
                while (!vOutputDone) {
                    int outIdx = vEnc.dequeueOutputBuffer(vInfo, 1500);
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break;
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (vTrack < 0) vTrack = muxer.addTrack(vEnc.getOutputFormat());
                        if (vTrack >= 0 && aTrack >= 0 && !muxerStarted) {
                            muxer.start();
                            muxerStarted = true;
                            flushPending(muxer, vTrack, pendingVideo);
                            flushPending(muxer, aTrack, pendingAudio);
                        }
                    } else if (outIdx >= 0) {
                        if ((vInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && vInfo.size > 0) {
                            ByteBuffer outBuf = vEnc.getOutputBuffer(outIdx);
                            if (muxerStarted) {
                                outBuf.position(vInfo.offset);
                                outBuf.limit(vInfo.offset + vInfo.size);
                                muxer.writeSampleData(vTrack, outBuf, vInfo);
                            } else {
                                pendingVideo.add(new PendingSample(outBuf, vInfo));
                            }
                        }
                        vEnc.releaseOutputBuffer(outIdx, false);
                        if ((vInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            vOutputDone = true;
                        }
                    }
                }

                // 4. Drain audio encoder
                while (!aOutputDone) {
                    int outIdx = aEnc.dequeueOutputBuffer(aInfo, 1500);
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break;
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (aTrack < 0) aTrack = muxer.addTrack(aEnc.getOutputFormat());
                        if (vTrack >= 0 && aTrack >= 0 && !muxerStarted) {
                            muxer.start();
                            muxerStarted = true;
                            flushPending(muxer, vTrack, pendingVideo);
                            flushPending(muxer, aTrack, pendingAudio);
                        }
                    } else if (outIdx >= 0) {
                        if ((aInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && aInfo.size > 0) {
                            ByteBuffer outBuf = aEnc.getOutputBuffer(outIdx);
                            if (muxerStarted) {
                                outBuf.position(aInfo.offset);
                                outBuf.limit(aInfo.offset + aInfo.size);
                                muxer.writeSampleData(aTrack, outBuf, aInfo);
                            } else {
                                pendingAudio.add(new PendingSample(outBuf, aInfo));
                            }
                        }
                        aEnc.releaseOutputBuffer(outIdx, false);
                        if ((aInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            aOutputDone = true;
                        }
                    }
                }
            }
        } finally {
            if (htmlRenderer != null) {
                try { htmlRenderer.release(); } catch (Exception ignored) {}
            }
            preparedMedia.release();
            frameBmp.recycle();
            try { prevSceneFrame.recycle(); } catch (Exception ignored) {}
            try { eglInput.release(); } catch (Exception ignored) {}
            try { vEnc.stop(); vEnc.release(); } catch (Exception ignored) {}
            try { aEnc.stop(); aEnc.release(); } catch (Exception ignored) {}
            if (muxerStarted) {
                try { muxer.stop(); } catch (Exception ignored) {}
            }
            try { muxer.release(); } catch (Exception ignored) {}
        }

        if (cb != null) cb.onProgress(95, "Saving JarvisOS Media film to Gallery...");
        Uri savedUri = saveToMediaStore(ctx, outMp4, script.title);

        RenderResult rr = new RenderResult();
        rr.mp4File = outMp4;
        rr.thumbFile = outThumb;
        rr.threeHtmlFile = exportedThreeHtml;
        rr.mediaStoreUri = savedUri;
        rr.script = script;
        rr.durationSec = audio.totalDurationSec;
        if (cb != null) cb.onProgress(100, "3D Video ready in Movies/JarvisOS!");
        return rr;
    }

    private static void flushPending(MediaMuxer muxer, int track, List<PendingSample> samples) {
        if (track < 0 || samples.isEmpty()) return;
        for (PendingSample ps : samples) {
            muxer.writeSampleData(track, ByteBuffer.wrap(ps.data), ps.info);
        }
        samples.clear();
    }

    private static void drawKenBurnsBackdrop(Canvas canvas, Bitmap bg, int w, int h, float prog) {
        if (canvas == null) return;
        if (bg == null || bg.isRecycled()) {
            canvas.drawColor(android.graphics.Color.rgb(6, 10, 24));
            return;
        }
        float bw = Math.max(1f, bg.getWidth());
        float bh = Math.max(1f, bg.getHeight());
        float scale = Math.max(w / bw, h / bh) * (1.0f + 0.08f * prog);
        float dx = (w - bw * scale) * (0.5f + 0.06f * (prog - 0.5f));
        float dy = (h - bh * scale) * 0.5f;
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.setScale(scale, scale);
        m.postTranslate(dx, dy);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);
        canvas.drawBitmap(bg, m, p);
    }

    private static int findSceneIndex(float t, float[] starts) {
        int res = 0;
        for (int i = 0; i < starts.length; i++) {
            if (t >= starts[i]) res = i;
        }
        return res;
    }

    private static Uri saveToMediaStore(Context ctx, File mp4, String title) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null;
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Video.Media.DISPLAY_NAME, mp4.getName());
            cv.put(MediaStore.Video.Media.TITLE, title);
            cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            cv.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/JarvisOS");
            Uri uri = ctx.getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri != null) {
                try (OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                     FileInputStream fis = new FileInputStream(mp4)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = fis.read(buf)) != -1) os.write(buf, 0, n);
                }
            }
            return uri;
        } catch (Exception ignored) {
            return null;
        }
    }
}
