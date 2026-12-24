package com.israil.jarvisos.media;

import android.content.Context;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Generates per-scene voiceover PCM (44100 Hz mono) + exact word timings for karaoke captions.
 * Primary: ElevenLabs Studio (Viraj/Bunty/Laksh) & Free Microsoft Edge Online Neural v2.
 * Offline Fallback: Natural high-quality Indian/Hindi local Android voice (never raw chimes when TTS works).
 */
public class VoiceSynthEngine {

    public static final int TARGET_RATE = 44100;

    public static class SceneAudio {
        public short[] samples44k;
        public float durationSec;
        public final List<EdgeTtsV2.WordTiming> words = new ArrayList<>();
        public String provider = "edge_neural";
    }

    public static List<SceneAudio> synthesizeScenes(Context ctx, MediaPrefsAdapter prefs, StoryScript script) {
        List<SceneAudio> out = new ArrayList<>();
        File cacheDir = new File(ctx.getCacheDir(), "tts_wav");
        if (!cacheDir.exists()) cacheDir.mkdirs();

        TextToSpeechWrapper tts = null;
        try {
            for (int i = 0; i < script.scenes.size(); i++) {
                StoryScript.Scene sc = script.scenes.get(i);
                short[] pcm = null;
                List<EdgeTtsV2.WordTiming> wordList = new ArrayList<>();
                String usedProvider = "offline_tts";

                // 1. Primary: ElevenLabs Studio / Edge Online Neural v2 / Gemini HD -> 44.1kHz + word timings
                try {
                    NeuralTtsEngine.SynthResult neural = NeuralTtsEngine.synthesizeWithWords(ctx, prefs, sc.narration);
                    if (neural != null && neural.pcm24k != null && neural.pcm24k.length >= 2400) {
                        pcm = resampleMono(neural.pcm24k, NeuralTtsEngine.SAMPLE_RATE, TARGET_RATE);
                        wordList.addAll(neural.words);
                        usedProvider = neural.provider != null ? neural.provider : "edge_neural";
                    }
                } catch (Exception ignored) {}

                // 2. Offline Fallback ONLY if Neural TTS could not synthesize
                if (pcm == null || pcm.length < TARGET_RATE / 2) {
                    if (tts == null) tts = new TextToSpeechWrapper(ctx, prefs);
                    if (tts.isReady()) {
                        File wav = new File(cacheDir, "scene_" + i + ".wav");
                        if (wav.exists()) wav.delete();
                        if (tts.synthesize(sc.narration, wav, "u_" + i)) {
                            pcm = readWavAs44kMono(wav);
                        }
                        if (wav.exists()) wav.delete();
                    }
                }

                if (pcm == null || pcm.length < TARGET_RATE / 2) {
                    float estSec = Math.max(1.8f, Math.min(4.8f, sc.narration.length() / 13f));
                    pcm = new short[(int) (estSec * TARGET_RATE)];
                    usedProvider = "silent_caption";
                }

                if (wordList.isEmpty()) {
                    float speechDur = pcm.length / (float) TARGET_RATE;
                    wordList.addAll(NeuralTtsEngine.estimateWordTimings(sc.narration, speechDur));
                }

                int tail = (int) (0.22f * TARGET_RATE);
                short[] padded = new short[pcm.length + tail];
                System.arraycopy(pcm, 0, padded, 0, pcm.length);

                SceneAudio sa = new SceneAudio();
                sa.samples44k = padded;
                sa.durationSec = padded.length / (float) TARGET_RATE;
                sa.words.addAll(wordList);
                sa.provider = usedProvider;
                out.add(sa);
            }
        } finally {
            if (tts != null) tts.shutdown();
        }
        return out;
    }

    public static void selectBestNaturalTtsVoice(TextToSpeech tts, Locale preferredLocale) {
        if (tts == null) return;
        try {
            int res = tts.setLanguage(preferredLocale);
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setLanguage(new Locale("en", "IN"));
            }
            Set<Voice> voices = tts.getVoices();
            if (voices == null || voices.isEmpty()) return;
            Voice best = null;
            int bestScore = -1;
            String wantLang = preferredLocale != null ? preferredLocale.getLanguage() : "hi";
            for (Voice v : voices) {
                if (v == null || v.getLocale() == null) continue;
                String name = v.getName() != null ? v.getName().toLowerCase(Locale.US) : "";
                String lang = v.getLocale().getLanguage();
                if (!lang.equals(wantLang) && !"hi".equals(lang) && !"en".equals(lang)) continue;
                Set<String> feats = v.getFeatures();
                boolean notInstalled = feats != null && feats.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED);
                if (notInstalled) continue;
                int score = v.getQuality();
                if (lang.equals(wantLang)) score += 300;
                if ("IN".equalsIgnoreCase(v.getLocale().getCountry())) score += 200;
                if (name.contains("local") || !v.isNetworkConnectionRequired()) score += 80;
                if (name.contains("hid") || name.contains("in-x")) score += 60;
                if (score > bestScore) {
                    bestScore = score;
                    best = v;
                }
            }
            if (best != null) tts.setVoice(best);
        } catch (Exception ignored) {}
    }

    public static short[] readWavAs44kMono(File wavFile) {
        try (FileInputStream fis = new FileInputStream(wavFile)) {
            byte[] all = new byte[(int) wavFile.length()];
            int read = 0;
            while (read < all.length) {
                int r = fis.read(all, read, all.length - read);
                if (r <= 0) break;
                read += r;
            }
            if (all.length < 44) return null;

            int pos = 12;
            int channels = 1;
            int sampleRate = 22050;
            int bitsPerSample = 16;
            int dataOffset = -1;
            int dataSize = 0;

            while (pos + 8 <= all.length) {
                String chunkId = new String(all, pos, 4, StandardCharsets.US_ASCII);
                int chunkSize = ByteBuffer.wrap(all, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                pos += 8;
                if ("fmt ".equals(chunkId) && pos + 16 <= all.length) {
                    channels = ByteBuffer.wrap(all, pos + 2, 2).order(ByteOrder.LITTLE_ENDIAN).getShort() & 0xFFFF;
                    sampleRate = ByteBuffer.wrap(all, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    bitsPerSample = ByteBuffer.wrap(all, pos + 14, 2).order(ByteOrder.LITTLE_ENDIAN).getShort() & 0xFFFF;
                } else if ("data".equals(chunkId)) {
                    dataOffset = pos;
                    dataSize = Math.min(Math.max(0, chunkSize), all.length - pos);
                    break;
                }
                pos += Math.max(0, chunkSize) + (chunkSize % 2);
            }

            if (dataOffset < 0 || dataSize <= 0 || bitsPerSample != 16) return null;
            int frames = dataSize / (2 * Math.max(1, channels));
            short[] mono = new short[frames];
            ByteBuffer bb = ByteBuffer.wrap(all, dataOffset, dataSize).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < frames; i++) {
                int sum = 0;
                for (int ch = 0; ch < channels; ch++) sum += bb.getShort();
                mono[i] = (short) (sum / channels);
            }
            return resampleMono(mono, sampleRate, TARGET_RATE);
        } catch (Exception e) {
            return null;
        }
    }

    public static short[] resampleMono(short[] src, int srcRate, int dstRate) {
        if (src == null || src.length == 0 || srcRate == dstRate) return src;
        int dstLen = (int) Math.max(1, ((long) src.length * dstRate) / srcRate);
        short[] dst = new short[dstLen];
        double ratio = (double) (src.length - 1) / Math.max(1, dstLen - 1);
        for (int i = 0; i < dstLen; i++) {
            double idx = i * ratio;
            int lo = (int) idx;
            int hi = Math.min(src.length - 1, lo + 1);
            double frac = idx - lo;
            dst[i] = (short) (src[lo] * (1.0 - frac) + src[hi] * frac);
        }
        return dst;
    }

    private static class TextToSpeechWrapper {
        private TextToSpeech tts;
        private boolean ready = false;

        TextToSpeechWrapper(Context ctx, MediaPrefsAdapter prefs) {
            CountDownLatch initLatch = new CountDownLatch(1);
            AtomicBoolean ok = new AtomicBoolean(false);
            tts = new TextToSpeech(ctx.getApplicationContext(), status -> {
                if (status == TextToSpeech.SUCCESS) {
                    Locale loc = "en".equals(prefs.getLang()) ? new Locale("en", "IN") : new Locale("hi", "IN");
                    selectBestNaturalTtsVoice(tts, loc);
                    tts.setSpeechRate(Math.max(0.88f, Math.min(1.25f, prefs.getTtsSpeedPct() / 100f)));
                    tts.setPitch(Math.max(0.88f, Math.min(1.15f, prefs.getTtsPitchPct() / 100f)));
                    ok.set(true);
                }
                initLatch.countDown();
            });
            try { initLatch.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            this.ready = ok.get();
        }

        boolean isReady() { return ready && tts != null; }

        boolean synthesize(String text, File outFile, String uttId) {
            if (!isReady()) return false;
            CountDownLatch latch = new CountDownLatch(1);
            AtomicBoolean success = new AtomicBoolean(false);
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String utteranceId) {}
                @Override public void onDone(String utteranceId) {
                    if (uttId.equals(utteranceId)) { success.set(true); latch.countDown(); }
                }
                @Override public void onError(String utteranceId) {
                    if (uttId.equals(utteranceId)) latch.countDown();
                }
            });
            Bundle params = new Bundle();
            if (tts.synthesizeToFile(text, params, outFile, uttId) != TextToSpeech.SUCCESS) return false;
            try { latch.await(15, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            return success.get() && outFile.exists() && outFile.length() > 100;
        }

        void shutdown() {
            if (tts != null) {
                try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {}
            }
        }
    }
}
