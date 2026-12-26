package com.israil.jarvisos.media;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Natural Neural HD Voice Engine for JarvisOS Videos AND Live/Orb Speech.
 * Priority:
 *  1) ElevenLabs Multilingual v2 / Flash v2.5 (Viraj K24eC7JpUgk8zMtQYrpV / Bunty / Laksh when key configured)
 *  2) Microsoft Edge Online Neural TTS v2 (hi-IN-MadhurNeural / SwaraNeural / en-IN-PrabhatNeural - ZERO KEY!)
 *  3) OpenAI TTS (when configured)
 *  4) Gemini 2.5 Flash Native HD Audio TTS (when AIza key configured)
 */
public class NeuralTtsEngine {

    public static final int SAMPLE_RATE = 24000;
    private static final Object TRACK_LOCK = new Object();
    private static AudioTrack activeTrack = null;
    private static final AtomicBoolean stopFlag = new AtomicBoolean(false);

    public static class SynthResult {
        public short[] pcm24k;
        public final List<EdgeTtsV2.WordTiming> words = new ArrayList<>();
        public String provider = "";
    }

    public interface LiveSpeechCallback {
        void onStart(String providerLabel);
        void onComplete(boolean completedCleanly);
    }

    public static String cleanSpeechText(String rawText) {
        if (rawText == null) return "";
        String s = rawText
                .replaceAll("https?://\\S+", " ")
                .replaceAll("```[\\s\\S]*?```", " ")
                .replaceAll("[*_`#>|~\\[\\]]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return s;
    }

    public static short[] synthesize24kPcm(Context ctx, MediaPrefsAdapter prefs, String rawText) {
        SynthResult res = synthesizeWithWords(ctx, prefs, rawText);
        return res != null ? res.pcm24k : null;
    }

    public static SynthResult synthesizeWithWords(Context ctx, MediaPrefsAdapter prefs, String rawText) {
        SynthResult res = new SynthResult();
        if (prefs == null || rawText == null) return res;
        String text = cleanSpeechText(rawText);
        if (text.isEmpty()) return res;

        String mode = prefs.getTtsProvider();
        if ("device_tts".equalsIgnoreCase(mode)) {
            return res;
        }

        String elevenKey = prefs.getElevenLabsKey();
        String openaiKey = prefs.getOpenAiTtsKey();

        // 0. Explicit Offline Sherpa-ONNX Neural Voice (Piper Hindi INT8 / Kokoro-82M)
        if (ctx != null && OfflineSherpaTts.isExplicitOfflineProvider(mode)) {
            short[] spcm = OfflineSherpaTts.synthesize24kPcm(
                    ctx, mode, prefs.getElevenLabsVoiceId(), prefs.getEffectiveEdgeVoice(),
                    prefs.getTtsSpeedPct(), text, true);
            if (spcm != null && spcm.length > 1200) {
                res.pcm24k = spcm;
                res.provider = "sherpa_neural";
                res.words.addAll(estimateWordTimings(text, spcm.length / (float) SAMPLE_RATE));
                return res;
            }
        }

        // 1. ElevenLabs Studio Hindi/Hinglish Voices (Viraj / Bunty / Laksh) when key exists
        if (("elevenlabs".equalsIgnoreCase(mode) || "auto_neural".equalsIgnoreCase(mode)) && !elevenKey.isEmpty()) {
            short[] pcm = tryElevenLabs24k(elevenKey, prefs.getElevenLabsVoiceId(), text);
            if (pcm != null && pcm.length > 1200) {
                res.pcm24k = pcm;
                res.provider = "elevenlabs";
                res.words.addAll(estimateWordTimings(text, pcm.length / (float) SAMPLE_RATE));
                return res;
            }
        }

        // 2. OpenAI TTS when explicitly picked or key configured alongside openai mode
        if ("openai".equalsIgnoreCase(mode) && !openaiKey.isEmpty()) {
            short[] pcm = tryOpenAi24k(openaiKey, prefs.getOpenAiTtsVoice(), text);
            if (pcm != null && pcm.length > 1200) {
                res.pcm24k = pcm;
                res.provider = "openai";
                res.words.addAll(estimateWordTimings(text, pcm.length / (float) SAMPLE_RATE));
                return res;
            }
        }

        // 3. Gemini Prebuilt Voice ONLY when user explicitly chose gemini mode
        if ("gemini".equalsIgnoreCase(mode)) {
            short[] gem = tryGeminiTts24k(prefs, text);
            if (gem != null && gem.length > 1200) {
                res.pcm24k = gem;
                res.provider = "gemini";
                res.words.addAll(estimateWordTimings(text, gem.length / (float) SAMPLE_RATE));
                return res;
            }
        }

        // 4. Primary Zero-Key Natural Neural Voice: Microsoft Edge Neural v2 (+ exact WordBoundary timings!)
        if (ctx != null) {
            EdgeTtsV2.EdgeAudioResult edge = EdgeTtsV2.synthesizeMp3(
                    prefs.getEffectiveEdgeVoice(), text, prefs.getTtsSpeedPct(), prefs.getTtsPitchPct());
            if (edge != null && edge.mp3Bytes != null && edge.mp3Bytes.length > 512) {
                short[] pcm = decodeMp3To24kPcm(ctx, edge.mp3Bytes);
                if (pcm != null && pcm.length > 1200) {
                    res.pcm24k = pcm;
                    res.provider = "edge_neural";
                    if (!edge.words.isEmpty()) {
                        res.words.addAll(edge.words);
                    } else {
                        res.words.addAll(estimateWordTimings(text, pcm.length / (float) SAMPLE_RATE));
                    }
                    return res;
                }
            }
        }

        // 5. Fallback cascade: Gemini -> ElevenLabs -> OpenAI
        short[] gem = tryGeminiTts24k(prefs, text);
        if (gem != null && gem.length > 1200) {
            res.pcm24k = gem;
            res.provider = "gemini";
            res.words.addAll(estimateWordTimings(text, gem.length / (float) SAMPLE_RATE));
            return res;
        }
        if (!elevenKey.isEmpty() && !"elevenlabs".equalsIgnoreCase(mode)) {
            short[] pcm = tryElevenLabs24k(elevenKey, prefs.getElevenLabsVoiceId(), text);
            if (pcm != null && pcm.length > 1200) {
                res.pcm24k = pcm;
                res.provider = "elevenlabs";
                res.words.addAll(estimateWordTimings(text, pcm.length / (float) SAMPLE_RATE));
                return res;
            }
        }
        if (!openaiKey.isEmpty() && !"openai".equalsIgnoreCase(mode)) {
            short[] pcm = tryOpenAi24k(openaiKey, prefs.getOpenAiTtsVoice(), text);
            if (pcm != null && pcm.length > 1200) {
                res.pcm24k = pcm;
                res.provider = "openai";
                res.words.addAll(estimateWordTimings(text, pcm.length / (float) SAMPLE_RATE));
                return res;
            }
        }
        // 6. Zero-Key Offline Neural Fallback (cached Piper Hindi / Kokoro-82M, beats robotic device TTS)
        if (ctx != null) {
            short[] spcm = OfflineSherpaTts.synthesize24kPcm(
                    ctx, mode, prefs.getElevenLabsVoiceId(), prefs.getEffectiveEdgeVoice(),
                    prefs.getTtsSpeedPct(), text, false);
            if (spcm != null && spcm.length > 1200) {
                res.pcm24k = spcm;
                res.provider = "sherpa_offline";
                res.words.addAll(estimateWordTimings(text, spcm.length / (float) SAMPLE_RATE));
                return res;
            }
        }
        return res;
    }

    public static List<EdgeTtsV2.WordTiming> estimateWordTimings(String text, float durationSec) {
        List<EdgeTtsV2.WordTiming> out = new ArrayList<>();
        if (text == null || text.trim().isEmpty() || durationSec <= 0.1f) return out;
        String[] tokens = text.trim().split("\\s+");
        if (tokens.length == 0) return out;
        double totalWeight = 0.0;
        double[] weights = new double[tokens.length];
        for (int i = 0; i < tokens.length; i++) {
            weights[i] = Math.max(2.0, tokens[i].length() + 1.2);
            totalWeight += weights[i];
        }
        double usableDur = Math.max(0.2, durationSec - 0.12);
        double cursor = 0.05;
        for (int i = 0; i < tokens.length; i++) {
            double wd = usableDur * (weights[i] / totalWeight);
            out.add(new EdgeTtsV2.WordTiming(tokens[i], (float) cursor, (float) (cursor + wd)));
            cursor += wd;
        }
        return out;
    }

    public static short[] decodeMp3To24kPcm(Context ctx, byte[] mp3Bytes) {
        if (ctx == null || mp3Bytes == null || mp3Bytes.length < 256) return null;
        File tmpFile = null;
        MediaExtractor extractor = null;
        MediaCodec codec = null;
        try {
            File dir = new File(ctx.getCacheDir(), "edge_mp3");
            if (!dir.exists()) dir.mkdirs();
            tmpFile = File.createTempFile("edge_", ".mp3", dir);
            try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                fos.write(mp3Bytes);
            }

            extractor = new MediaExtractor();
            extractor.setDataSource(tmpFile.getAbsolutePath());
            int trackIdx = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIdx = i;
                    format = f;
                    break;
                }
            }
            if (trackIdx < 0 || format == null) return null;
            extractor.selectTrack(trackIdx);

            String mime = format.getString(MediaFormat.KEY_MIME);
            int srcRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : SAMPLE_RATE;
            int srcChannels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            ByteArrayOutputStream pcmOut = new ByteArrayOutputStream();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean sawInputEos = false;
            boolean sawOutputEos = false;
            long deadlineMs = System.currentTimeMillis() + 12000L;

            while (!sawOutputEos && System.currentTimeMillis() < deadlineMs) {
                if (!sawInputEos) {
                    int inIdx = codec.dequeueInputBuffer(8000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        int sampleSize = inBuf != null ? extractor.readSampleData(inBuf, 0) : -1;
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            sawInputEos = true;
                        } else {
                            long pts = extractor.getSampleTime();
                            codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0);
                            extractor.advance();
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 8000);
                if (outIdx >= 0) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawOutputEos = true;
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        byte[] chunk = new byte[info.size];
                        outBuf.position(info.offset);
                        outBuf.get(chunk);
                        pcmOut.write(chunk);
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                }
            }

            byte[] raw = pcmOut.toByteArray();
            if (raw.length < 4) return null;
            int frames = raw.length / (2 * Math.max(1, srcChannels));
            short[] mono = new short[frames];
            ByteBuffer bb = ByteBuffer.wrap(raw, 0, frames * 2 * Math.max(1, srcChannels)).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < frames; i++) {
                int sum = 0;
                for (int c = 0; c < srcChannels; c++) sum += bb.getShort();
                mono[i] = (short) (sum / Math.max(1, srcChannels));
            }
            return srcRate == SAMPLE_RATE ? mono : VoiceSynthEngine.resampleMono(mono, srcRate, SAMPLE_RATE);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) {}
                try { codec.release(); } catch (Exception ignored) {}
            }
            if (extractor != null) {
                try { extractor.release(); } catch (Exception ignored) {}
            }
            if (tmpFile != null && tmpFile.exists()) {
                try { tmpFile.delete(); } catch (Exception ignored) {}
            }
        }
    }

    public static boolean speakLiveBlocking(Context ctx, MediaPrefsAdapter prefs, String text, boolean inPhoneCall, LiveSpeechCallback cb) {
        stopFlag.set(false);
        SynthResult synth = synthesizeWithWords(ctx, prefs, text);
        short[] pcm = synth != null ? synth.pcm24k : null;
        if (pcm == null || pcm.length < 400 || stopFlag.get()) {
            return false;
        }

        AudioTrack track = null;
        try {
            int minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minBuf, SAMPLE_RATE / 4 * 2);

            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(inPhoneCall ? AudioAttributes.USAGE_VOICE_COMMUNICATION : AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build();

            track = new AudioTrack(attrs, fmt, bufBytes, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
            synchronized (TRACK_LOCK) {
                stopLivePlaybackLocked();
                if (stopFlag.get()) {
                    try { track.release(); } catch (Exception ignored) {}
                    return false;
                }
                activeTrack = track;
            }
            if (cb != null) {
                String lbl = "elevenlabs".equals(synth.provider) ? "ElevenLabs Studio" : "Edge Neural HD";
                cb.onStart(lbl);
            }
            track.play();

            byte[] byteBuf = new byte[4096];
            int pos = 0;
            while (pos < pcm.length && !stopFlag.get()) {
                int chunkSamples = Math.min(byteBuf.length / 2, pcm.length - pos);
                ByteBuffer bb = ByteBuffer.wrap(byteBuf, 0, chunkSamples * 2).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < chunkSamples; i++) {
                    bb.putShort(pcm[pos + i]);
                }
                int written = track.write(byteBuf, 0, chunkSamples * 2);
                if (written < 0) break;
                pos += chunkSamples;
            }

            if (!stopFlag.get()) {
                try { Thread.sleep(160); } catch (InterruptedException ignored) {}
            }
            if (cb != null) cb.onComplete(!stopFlag.get());
            return true;
        } catch (Throwable e) {
            if (cb != null) cb.onComplete(false);
            return false;
        } finally {
            synchronized (TRACK_LOCK) {
                if (activeTrack == track) activeTrack = null;
            }
            if (track != null) {
                try { track.pause(); track.flush(); } catch (Exception ignored) {}
                try { track.release(); } catch (Exception ignored) {}
            }
        }
    }

    public static void stopLivePlayback() {
        stopFlag.set(true);
        synchronized (TRACK_LOCK) {
            stopLivePlaybackLocked();
        }
    }

    private static void stopLivePlaybackLocked() {
        if (activeTrack != null) {
            try { activeTrack.pause(); } catch (Exception ignored) {}
            try { activeTrack.flush(); } catch (Exception ignored) {}
            try { activeTrack.release(); } catch (Exception ignored) {}
            activeTrack = null;
        }
    }

    private static volatile long geminiTtsCooldownUntilMs = 0L;

    private static short[] tryGeminiTts24k(MediaPrefsAdapter prefs, String text) {
        if (System.currentTimeMillis() < geminiTtsCooldownUntilMs) return null;
        LinkedHashSet<String> keySet = new LinkedHashSet<>(prefs.getReadyGeminiKeyPool());
        String cloudKey = prefs.getGoogleCloudApiKey();
        if (cloudKey != null && !cloudKey.trim().isEmpty()) {
            keySet.add(cloudKey.trim());
        }
        List<String> keys = new ArrayList<>(keySet);
        if (keys.isEmpty()) return null;

        String voiceName = prefs.getGeminiPrebuiltVoice();
        String cappedText = text.length() > 1400 ? text.substring(0, 1400) : text;

        String[] models = {"gemini-2.5-flash-preview-tts"};
        boolean triedAnyKey = false;
        for (String key : keys) {
            if (key == null || key.startsWith("AQ.")) continue;
            triedAnyKey = true;
            for (String model : models) {
                try {
                    String endpoint = "https://generativelanguage.googleapis.com/v1beta/models/"
                            + model + ":generateContent?key=" + key;
                    JSONObject body = new JSONObject()
                            .put("contents", new JSONArray().put(
                                    new JSONObject().put("parts", new JSONArray().put(
                                            new JSONObject().put("text", cappedText)))))
                            .put("generationConfig", new JSONObject()
                                    .put("responseModalities", new JSONArray().put("AUDIO"))
                                    .put("speechConfig", new JSONObject().put("voiceConfig",
                                            new JSONObject().put("prebuiltVoiceConfig",
                                                    new JSONObject().put("voiceName", voiceName)))));

                    Map<String, String> hdr = new HashMap<>();
                    byte[] respBytes = postForBytes(endpoint, hdr, body.toString(), 9000);
                    if (respBytes == null || respBytes.length < 30) continue;

                    JSONObject j = new JSONObject(new String(respBytes, StandardCharsets.UTF_8));
                    JSONArray cands = j.optJSONArray("candidates");
                    if (cands == null || cands.length() == 0) continue;
                    JSONArray parts = cands.getJSONObject(0).getJSONObject("content").getJSONArray("parts");
                    for (int i = 0; i < parts.length(); i++) {
                        JSONObject inline = parts.getJSONObject(i).optJSONObject("inlineData");
                        if (inline != null && inline.has("data")) {
                            String b64 = inline.getString("data");
                            byte[] rawPcm = Base64.decode(b64, Base64.DEFAULT);
                            short[] samples = bytesLeToShorts(rawPcm);
                            if (samples != null && samples.length > 400) return samples;
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        if (triedAnyKey) {
            geminiTtsCooldownUntilMs = System.currentTimeMillis() + 90_000L;
        }
        return null;
    }

    private static short[] tryElevenLabs24k(String apiKey, String voiceId, String text) {
        String vid = (voiceId == null || voiceId.trim().isEmpty()) ? "K24eC7JpUgk8zMtQYrpV" : voiceId.trim();
        String[] models = {"eleven_multilingual_v2", "eleven_flash_v2_5"};
        for (String model : models) {
            try {
                String url = "https://api.elevenlabs.io/v1/text-to-speech/" + vid + "?output_format=pcm_24000";
                JSONObject body = new JSONObject()
                        .put("text", text.length() > 1600 ? text.substring(0, 1600) : text)
                        .put("model_id", model)
                        .put("voice_settings", new JSONObject()
                                .put("stability", 0.42)
                                .put("similarity_boost", 0.80)
                                .put("style", 0.32)
                                .put("use_speaker_boost", true));
                Map<String, String> hdr = new HashMap<>();
                hdr.put("xi-api-key", apiKey.trim());
                byte[] raw = postForBytes(url, hdr, body.toString(), 22000);
                short[] s = bytesLeToShorts(raw);
                if (s != null && s.length > 800) return s;
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static short[] tryOpenAi24k(String apiKey, String voice, String text) {
        try {
            String v = (voice == null || voice.trim().isEmpty()) ? "nova" : voice.trim().toLowerCase(Locale.US);
            String[] models = {"gpt-4o-mini-tts", "tts-1"};
            for (String m : models) {
                JSONObject body = new JSONObject()
                        .put("model", m)
                        .put("voice", v)
                        .put("input", text.length() > 1600 ? text.substring(0, 1600) : text)
                        .put("response_format", "pcm");
                Map<String, String> hdr = new HashMap<>();
                hdr.put("Authorization", "Bearer " + apiKey.trim());
                byte[] raw = postForBytes("https://api.openai.com/v1/audio/speech", hdr, body.toString(), 22000);
                short[] s = bytesLeToShorts(raw);
                if (s != null && s.length > 400) return s;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static short[] bytesLeToShorts(byte[] raw) {
        if (raw == null || raw.length < 4) return null;
        int n = raw.length / 2;
        short[] out = new short[n];
        ByteBuffer.wrap(raw, 0, n * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out);
        return out;
    }

    private static byte[] postForBytes(String urlStr, Map<String, String> headers, String jsonBody, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(timeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            try (InputStream is = conn.getInputStream();
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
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
}
