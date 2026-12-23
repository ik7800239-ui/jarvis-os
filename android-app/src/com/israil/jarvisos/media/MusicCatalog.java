package com.israil.jarvisos.media;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Keyless Music Search (iTunes 30s M4A previews + Audius full MP3 tracks)
 * and native MediaExtractor + MediaCodec decoder to 44100 Hz mono PCM.
 */
public class MusicCatalog {

    public static class SongTrack {
        public String title;
        public String artist;
        public String source;
        public String streamUrl;
        public String artworkUrl;
    }

    public static List<SongTrack> searchSongs(String query) {
        List<SongTrack> out = new ArrayList<>();
        if (query == null || query.trim().isEmpty()) return out;
        String q;
        try {
            q = URLEncoder.encode(query.trim(), "UTF-8");
        } catch (Exception e) {
            return out;
        }

        // 1. iTunes Search API (zero API key, huge Hindi/Bollywood/Punjabi/English catalog, 30s M4A)
        try {
            HttpJson.Resp it = HttpJson.get(
                "https://itunes.apple.com/search?term=" + q + "&media=music&entity=song&limit=7",
                null, 12000
            );
            if (it.ok && it.body != null) {
                JSONArray arr = new JSONObject(it.body).optJSONArray("results");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        String purl = o.optString("previewUrl", "");
                        if (!purl.isEmpty()) {
                            SongTrack st = new SongTrack();
                            st.title = o.optString("trackName", "Track");
                            st.artist = o.optString("artistName", "Artist");
                            st.source = "iTunes 30s";
                            st.streamUrl = purl;
                            st.artworkUrl = o.optString("artworkUrl100", "");
                            out.add(st);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}

        // 2. Audius Public API (zero API key, full indie/lofi/EDM MP3 tracks)
        try {
            HttpJson.Resp au = HttpJson.get(
                "https://api.audius.co/v1/tracks/search?query=" + q,
                null, 12000
            );
            if (au.ok && au.body != null) {
                JSONArray arr = new JSONObject(au.body).optJSONArray("data");
                if (arr != null) {
                    for (int i = 0; i < Math.min(5, arr.length()); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        String id = o.optString("id", "");
                        if (!id.isEmpty()) {
                            SongTrack st = new SongTrack();
                            st.title = o.optString("title", "Audius Track");
                            JSONObject user = o.optJSONObject("user");
                            st.artist = user != null ? user.optString("name", "Creator") : "Audius";
                            st.source = "Audius Full";
                            st.streamUrl = "https://api.audius.co/v1/tracks/" + id + "/stream";
                            JSONObject art = o.optJSONObject("artwork");
                            st.artworkUrl = art != null ? art.optString("150x150", "") : "";
                            out.add(st);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}

        return out;
    }

    public static short[] loadTrackAs44kMono(Context ctx, String sourceOrFile, int maxSec) {
        if (sourceOrFile == null || sourceOrFile.trim().isEmpty()) return null;
        File localFile = null;
        boolean tempDownload = false;

        try {
            if (sourceOrFile.startsWith("http://") || sourceOrFile.startsWith("https://")) {
                File cache = new File(ctx.getCacheDir(), "music_cache_" + Math.abs(sourceOrFile.hashCode()) + ".audio");
                if (!cache.exists() || cache.length() < 1024) {
                    if (!downloadWithRedirects(sourceOrFile, cache)) return null;
                    tempDownload = false; // keep cached for fast re-renders
                }
                localFile = cache;
            } else {
                File f = new File(sourceOrFile);
                if (!f.exists()) return null;
                localFile = f;
            }

            return decodeAudioFileTo44kMono(localFile, maxSec);
        } catch (Exception e) {
            return null;
        } finally {
            if (tempDownload && localFile != null) localFile.delete();
        }
    }

    private static boolean downloadWithRedirects(String urlStr, File dst) {
        HttpURLConnection conn = null;
        try {
            String cur = urlStr;
            for (int hop = 0; hop < 5; hop++) {
                conn = (HttpURLConnection) new URL(cur).openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(25000);
                conn.setInstanceFollowRedirects(true);
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || loc.isEmpty()) return false;
                    cur = loc;
                    continue;
                }
                if (code < 200 || code >= 300) return false;
                try (InputStream is = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(dst)) {
                    byte[] buf = new byte[16384];
                    int n;
                    long total = 0;
                    while ((n = is.read(buf)) != -1) {
                        fos.write(buf, 0, n);
                        total += n;
                        if (total > 15_000_000L) break; // cap 15MB safety
                    }
                }
                return dst.exists() && dst.length() > 1024;
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return false;
    }

    private static short[] decodeAudioFileTo44kMono(File file, int maxSec) throws Exception {
        MediaExtractor ext = new MediaExtractor();
        MediaCodec dec = null;
        try {
            ext.setDataSource(file.getAbsolutePath());
            int audioIdx = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ext.getTrackCount(); i++) {
                MediaFormat mf = ext.getTrackFormat(i);
                String mime = mf.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioIdx = i;
                    fmt = mf;
                    break;
                }
            }
            if (audioIdx < 0 || fmt == null) return null;

            ext.selectTrack(audioIdx);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            int srcRate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int chCount = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;

            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(fmt, null, null, 0);
            dec.start();

            long maxSrcSamples = (long) Math.max(10, maxSec + 2) * srcRate;
            short[] accum = new short[(int) Math.min(maxSrcSamples, 44100L * 70)];
            int written = 0;

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inDone = false;
            boolean outDone = false;

            while (!outDone && written < accum.length) {
                if (!inDone) {
                    int inIdx = dec.dequeueInputBuffer(5000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = dec.getInputBuffer(inIdx);
                        int sz = ext.readSampleData(inBuf, 0);
                        if (sz < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(inIdx, 0, sz, ext.getSampleTime(), 0);
                            ext.advance();
                        }
                    }
                }

                int outIdx = dec.dequeueOutputBuffer(info, 5000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = dec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) chCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                } else if (outIdx >= 0) {
                    if (info.size > 0) {
                        ByteBuffer outBuf = dec.getOutputBuffer(outIdx);
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        outBuf.order(ByteOrder.LITTLE_ENDIAN);
                        int frames = (info.size / 2) / Math.max(1, chCount);
                        for (int f = 0; f < frames && written < accum.length; f++) {
                            int sum = 0;
                            for (int ch = 0; ch < chCount; ch++) sum += outBuf.getShort();
                            accum[written++] = (short) (sum / Math.max(1, chCount));
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                }
            }

            if (written < 1000) return null;
            short[] exact = new short[written];
            System.arraycopy(accum, 0, exact, 0, written);
            return VoiceSynthEngine.resampleMono(exact, srcRate, VoiceSynthEngine.TARGET_RATE);
        } finally {
            try { if (dec != null) { dec.stop(); dec.release(); } } catch (Exception ignored) {}
            try { ext.release(); } catch (Exception ignored) {}
        }
    }
}
