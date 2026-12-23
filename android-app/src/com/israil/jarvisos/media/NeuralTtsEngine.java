package com.israil.jarvisos.media;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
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
 * Natural Neural HD Voice Engine for Auto3D Studio Videos AND Jarvis/AGY Live Speech.
 * Priority:
 *  1) ElevenLabs Multilingual v2 (raw 24kHz PCM if key configured)
 *  2) OpenAI TTS (raw 24kHz PCM if key configured)
 *  3) Gemini 2.5 Flash Native HD Audio TTS (uses existing Gemini Key pool with auto-rotation)
 * Never sounds robotic; zero external native codecs needed.
 */
public class NeuralTtsEngine {

    public static final int SAMPLE_RATE = 24000;
    private static final Object TRACK_LOCK = new Object();
    private static AudioTrack activeTrack = null;
    private static final AtomicBoolean stopFlag = new AtomicBoolean(false);

    public interface LiveSpeechCallback {
        void onStart(String providerLabel);
        void onComplete(boolean completedCleanly);
    }

    public static short[] synthesize24kPcm(Context ctx, MediaPrefsAdapter prefs, String rawText) {
        if (prefs == null || rawText == null) return null;
        String text = rawText.trim();
        if (text.isEmpty()) return null;

        String mode = prefs.getTtsProvider();
        if ("device_tts".equalsIgnoreCase(mode)) {
            return null;
        }

        String elevenKey = prefs.getElevenLabsKey();
        String openaiKey = prefs.getOpenAiTtsKey();

        if ("elevenlabs".equalsIgnoreCase(mode) || ("auto_neural".equalsIgnoreCase(mode) && !elevenKey.isEmpty())) {
            if (!elevenKey.isEmpty()) {
                short[] pcm = tryElevenLabs24k(elevenKey, prefs.getElevenLabsVoiceId(), text);
                if (pcm != null && pcm.length > 1200) return pcm;
            }
        }

        if ("openai".equalsIgnoreCase(mode) || ("auto_neural".equalsIgnoreCase(mode) && !openaiKey.isEmpty())) {
            if (!openaiKey.isEmpty()) {
                short[] pcm = tryOpenAi24k(openaiKey, prefs.getOpenAiTtsVoice(), text);
                if (pcm != null && pcm.length > 1200) return pcm;
            }
        }

        // Default & best free-with-existing-key HD human voice: Gemini 2.5 Flash Preview TTS
        short[] gem = tryGeminiTts24k(prefs, text);
        if (gem != null && gem.length > 1200) return gem;

        // Secondary fallback if preferred failed
        if (!elevenKey.isEmpty() && !"elevenlabs".equalsIgnoreCase(mode)) {
            short[] pcm = tryElevenLabs24k(elevenKey, prefs.getElevenLabsVoiceId(), text);
            if (pcm != null && pcm.length > 1200) return pcm;
        }
        if (!openaiKey.isEmpty() && !"openai".equalsIgnoreCase(mode)) {
            short[] pcm = tryOpenAi24k(openaiKey, prefs.getOpenAiTtsVoice(), text);
            if (pcm != null && pcm.length > 1200) return pcm;
        }
        return null;
    }

    public static boolean speakLiveBlocking(Context ctx, MediaPrefsAdapter prefs, String text, boolean inPhoneCall, LiveSpeechCallback cb) {
        stopFlag.set(false);
        short[] pcm = synthesize24kPcm(ctx, prefs, text);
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
            if (cb != null) cb.onStart("Neural HD");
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

        String voiceName = prefs.getJarvisVoiceName();
        if (voiceName.isEmpty()) voiceName = "Puck";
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
            // Avoid repeating failed network timeouts across 4 scenes on a render
            geminiTtsCooldownUntilMs = System.currentTimeMillis() + 90_000L;
        }
        return null;
    }

    private static short[] tryElevenLabs24k(String apiKey, String voiceId, String text) {
        try {
            String vid = (voiceId == null || voiceId.trim().isEmpty()) ? "21m00Tcm4TlvDq8ikWAM" : voiceId.trim();
            String url = "https://api.elevenlabs.io/v1/text-to-speech/" + vid + "?output_format=pcm_24000";
            JSONObject body = new JSONObject()
                    .put("text", text.length() > 1600 ? text.substring(0, 1600) : text)
                    .put("model_id", "eleven_multilingual_v2")
                    .put("voice_settings", new JSONObject().put("stability", 0.45).put("similarity_boost", 0.78));
            Map<String, String> hdr = new HashMap<>();
            hdr.put("xi-api-key", apiKey.trim());
            byte[] raw = postForBytes(url, hdr, body.toString(), 22000);
            return bytesLeToShorts(raw);
        } catch (Exception e) {
            return null;
        }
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
