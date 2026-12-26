package com.israil.jarvisos.media;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure Java studio background music synthesizer, cut-transition whoosh SFX generator,
 * voice-ducking mixer, word-timing timeline aligner, and AAC audio track encoder.
 */
public class AudioMixer {

    public static class TimelineAudio {
        public short[] mixed44k;
        public float[] sceneStartSec;
        public float[] sceneDurSec;
        public float totalDurationSec;
        public float[] frameEnergy;
        public final List<EdgeTtsV2.WordTiming> timelineWords = new ArrayList<>();
    }

    public static TimelineAudio buildTimeline(List<VoiceSynthEngine.SceneAudio> scenes, int bgmMood, int targetDurationSec, int fps) {
        return buildTimeline(scenes, bgmMood, targetDurationSec, fps, null);
    }

    public static TimelineAudio buildTimeline(List<VoiceSynthEngine.SceneAudio> scenes, int bgmMood, int targetDurationSec, int fps, short[] customMusic44k) {
        return buildTimeline(scenes, bgmMood, targetDurationSec, fps, customMusic44k, null);
    }

    public static TimelineAudio buildTimeline(List<VoiceSynthEngine.SceneAudio> scenes, int bgmMood, int targetDurationSec, int fps, short[] customMusic44k, float[] sceneWeights) {
        return buildTimeline(scenes, bgmMood, targetDurationSec, fps, customMusic44k, sceneWeights, null);
    }

    public static TimelineAudio buildTimeline(List<VoiceSynthEngine.SceneAudio> scenes, int bgmMood, int targetDurationSec, int fps, short[] customMusic44k, float[] sceneWeights, List<String> sceneRecipes) {
        int count = scenes.size();
        float[] starts = new float[count];
        float[] durs = new float[count];
        List<EdgeTtsV2.WordTiming> allWords = new ArrayList<>();

        float rawTotal = 0f;
        for (int i = 0; i < count; i++) {
            rawTotal += scenes.get(i).durationSec;
        }

        // Never inject blank dead silence between scenes! Only hold a brief outro beat at the very end if needed.
        float outroHold = (rawTotal < Math.max(8f, (float) targetDurationSec) && (bgmMood > 0 || customMusic44k != null))
                ? Math.min(1.1f, Math.max(0f, targetDurationSec - rawTotal))
                : 0.15f;
        float finalTotal = Math.max(4f, rawTotal + outroHold);

        int totalSamples = (int) (finalTotal * VoiceSynthEngine.TARGET_RATE);
        short[] mixed = new short[totalSamples];

        float cursor = 0f;
        for (int i = 0; i < count; i++) {
            starts[i] = cursor;
            VoiceSynthEngine.SceneAudio sa = scenes.get(i);
            short[] s = sa.samples44k;
            float dur = sa.durationSec + (i == count - 1 ? outroHold : 0f);
            durs[i] = dur;

            int offset = (int) (cursor * VoiceSynthEngine.TARGET_RATE);
            int copyLen = Math.min(s.length, totalSamples - offset);
            for (int k = 0; k < copyLen; k++) {
                mixed[offset + k] = s[k];
            }

            if (sa.words != null) {
                for (EdgeTtsV2.WordTiming wt : sa.words) {
                    float st = cursor + wt.startSec;
                    float en = cursor + wt.endSec;
                    allWords.add(new EdgeTtsV2.WordTiming(wt.word, st, en));
                }
            }
            cursor += dur;
        }

        // Compute voice-driven RMS energy before music mix
        int totalFrames = Math.max(1, (int) Math.ceil(finalTotal * fps));
        float[] energy = new float[totalFrames];
        int samplesPerFrame = VoiceSynthEngine.TARGET_RATE / fps;
        for (int f = 0; f < totalFrames; f++) {
            int s0 = f * samplesPerFrame;
            int s1 = Math.min(totalSamples, s0 + samplesPerFrame);
            double sq = 0;
            int cnt = Math.max(1, s1 - s0);
            for (int k = s0; k < s1; k++) {
                double v = mixed[k] / 32768.0;
                sq += v * v;
            }
            float rms = (float) Math.sqrt(sq / cnt);
            energy[f] = Math.min(1f, rms * 4.2f);
        }

        if (customMusic44k != null && customMusic44k.length > 4410) {
            int mLen = customMusic44k.length;
            int peak = 1;
            int scanStep = Math.max(1, mLen / 20000);
            for (int i = 0; i < mLen; i += scanStep) {
                int a = Math.abs((int) customMusic44k[i]);
                if (a > peak) peak = a;
            }
            double normScale = Math.max(0.45, Math.min(2.4, 22000.0 / peak));
            double duckEnv = 0.0;
            int xfade = Math.min(8820, mLen / 8);
            for (int i = 0; i < totalSamples; i++) {
                double t = i / (double) VoiceSynthEngine.TARGET_RATE;
                double voiceMag = Math.abs((int) mixed[i]) / 32768.0;
                double alpha = (voiceMag > duckEnv) ? 0.0025 : 0.00018;
                duckEnv += alpha * (voiceMag - duckEnv);
                double musicGain = (duckEnv > 0.032) ? 0.16 : 0.54;

                int idx = i % mLen;
                double mVal = customMusic44k[idx];
                if (idx >= mLen - xfade && i + xfade < totalSamples) {
                    double frac = (mLen - idx) / (double) xfade;
                    mVal = mVal * frac + customMusic44k[(idx + xfade) % mLen] * (1.0 - frac);
                }

                double fade = 1.0;
                if (t < 0.30) fade = t / 0.30;
                else if (finalTotal - t < 0.65) fade = Math.max(0.0, (finalTotal - t) / 0.65);

                double sum = mixed[i] * 0.96 + mVal * normScale * musicGain * fade;
                mixed[i] = (short) Math.max(-32760, Math.min(32760, sum));
            }
        } else if (bgmMood > 0) {
            // Warm Studio Multi-Harmonic Synth Pad + Sub-Bass + Subtle Rhythm Groove + Voice Ducking
            double[][] chords = getChordsForMood(bgmMood);
            double tempo = (bgmMood == 2) ? 1.9 : (bgmMood == 3 ? 0.6 : 1.15);
            double duckEnv = 0.0;
            long noiseSeed = 0x517CC1B7L;
            double lpHat = 0.0;
            for (int i = 0; i < totalSamples; i++) {
                double t = i / (double) VoiceSynthEngine.TARGET_RATE;
                double voiceMag = Math.abs((int) mixed[i]) / 32768.0;
                double alpha = (voiceMag > duckEnv) ? 0.0085 : 0.00095;
                duckEnv += alpha * (voiceMag - duckEnv);
                double bgmGain = (duckEnv > 0.028) ? 0.11 : 0.32;

                int chordIdx = ((int) (t * tempo * 0.5)) % chords.length;
                double[] ch = chords[chordIdx];
                double pad = 0.0;
                for (double f : ch) {
                    double p1 = Math.sin(2.0 * Math.PI * f * t);
                    double p2 = 0.28 * Math.sin(4.0 * Math.PI * f * t + 0.4);
                    double p3 = 0.12 * Math.sin(6.0 * Math.PI * f * t + 1.1);
                    pad += (p1 + p2 + p3) * 0.68;
                }
                pad /= ch.length;

                // Deep warm sub-bass on root note
                double sub = Math.sin(2.0 * Math.PI * (ch[0] * 0.5) * t) * 0.48;

                // Tight low-end kick + crisp snap snare on beats 2 & 4 + hi-hat groove
                double beatPhase = (t * tempo) % 1.0;
                double kick = (bgmMood == 2 || bgmMood == 1)
                        ? Math.exp(-beatPhase * 22.0) * Math.sin(2.0 * Math.PI * (86.0 - 48.0 * beatPhase) * beatPhase) * 0.45
                        : 0.0;

                noiseSeed = noiseSeed * 6364136223846793005L + 1442695040888963407L;
                double white = ((noiseSeed >>> 33) / (double) (1L << 31)) - 1.0;
                lpHat = lpHat * 0.65 + white * 0.35;
                double hp = white - lpHat;
                double hatPhase = (t * tempo * 2.0 + 0.5) % 1.0;
                double hat = (bgmMood == 2 || bgmMood == 1) ? hp * Math.exp(-hatPhase * 32.0) * 0.11 : 0.0;
                double snarePhase = (t * tempo * 0.5 + 0.5) % 1.0;
                double snare = (bgmMood == 2) ? (white * 0.22 + Math.sin(2.0 * Math.PI * 195.0 * snarePhase) * 0.16) * Math.exp(-snarePhase * 26.0) : 0.0;

                double fade = 1.0;
                if (t < 0.28) fade = t / 0.28;
                else if (finalTotal - t < 0.65) fade = Math.max(0.0, (finalTotal - t) / 0.65);

                double bgmSample = (pad * 0.28 + sub * 0.26 + kick + hat + snare) * 8600.0 * bgmGain * fade;
                double sum = mixed[i] * 0.96 + bgmSample;
                mixed[i] = (short) Math.max(-32760, Math.min(32760, sum));
            }
        }

        // Layer studio sound effects: intro sub-drop, pre-cut risers, cut whoosh+boom, UI pops, typing ticks, unlock chimes!
        mixProStudioSfx(mixed, starts, durs, VoiceSynthEngine.TARGET_RATE, sceneRecipes);

        for (int f = 0; f < totalFrames; f++) {
            if (energy[f] < 0.08f) {
                int s0 = f * samplesPerFrame;
                int s1 = Math.min(totalSamples, s0 + samplesPerFrame);
                double sq = 0;
                int cnt = Math.max(1, s1 - s0);
                for (int k = s0; k < s1; k++) {
                    double v = mixed[k] / 32768.0;
                    sq += v * v;
                }
                float rms = (float) Math.sqrt(sq / cnt);
                energy[f] = Math.max(energy[f], Math.min(0.85f, rms * 2.5f));
            }
        }

        TimelineAudio ta = new TimelineAudio();
        ta.mixed44k = mixed;
        ta.sceneStartSec = starts;
        ta.sceneDurSec = durs;
        ta.totalDurationSec = finalTotal;
        ta.frameEnergy = energy;
        ta.timelineWords.addAll(allWords);
        return ta;
    }

    private static void addSfxSample(short[] mixed, int idx, double val) {
        if (idx < 0 || idx >= mixed.length) return;
        double sum = mixed[idx] + val;
        mixed[idx] = (short) Math.max(-32760, Math.min(32760, sum));
    }

    private static void mixSubImpact(short[] mixed, int startIdx, int rate, double amp) {
        int len = (int) (0.28 * rate);
        for (int k = 0; k < len; k++) {
            double t = k / (double) rate;
            double freq = 92.0 - 54.0 * Math.min(1.0, t / 0.14);
            double env = Math.min(1.0, t / 0.008) * Math.exp(-t * 11.5);
            addSfxSample(mixed, startIdx + k, Math.sin(2.0 * Math.PI * freq * t) * env * amp);
        }
    }

    private static void mixUiPop(short[] mixed, int startIdx, int rate, double baseHz, double endHz, double amp) {
        int len = (int) (0.048 * rate);
        for (int k = 0; k < len; k++) {
            double t = k / (double) rate;
            double prog = k / (double) len;
            double freq = baseHz + (endHz - baseHz) * prog;
            double env = Math.sin(Math.PI * prog) * Math.exp(-prog * 1.4);
            addSfxSample(mixed, startIdx + k, Math.sin(2.0 * Math.PI * freq * t) * env * amp);
        }
    }

    private static void mixTickClick(short[] mixed, int startIdx, int rate, double hz, double amp) {
        int len = (int) (0.022 * rate);
        for (int k = 0; k < len; k++) {
            double t = k / (double) rate;
            double env = Math.exp(-t * 210.0);
            addSfxSample(mixed, startIdx + k, (Math.sin(2.0 * Math.PI * hz * t) + 0.4 * Math.sin(4.0 * Math.PI * hz * t)) * env * amp);
        }
    }

    private static void mixChime(short[] mixed, int startIdx, int rate, double amp) {
        double[] notes = {523.25, 659.25, 783.99};
        for (int n = 0; n < notes.length; n++) {
            int off = startIdx + (int) (n * 0.075 * rate);
            int len = (int) (0.24 * rate);
            for (int k = 0; k < len; k++) {
                double t = k / (double) rate;
                double env = Math.min(1.0, t / 0.008) * Math.exp(-t * 10.5);
                addSfxSample(mixed, off + k, Math.sin(2.0 * Math.PI * notes[n] * t) * env * amp);
            }
        }
    }

    private static void mixProStudioSfx(short[] mixed, float[] starts, float[] durs, int rate, List<String> sceneRecipes) {
        if (mixed == null || starts == null || starts.length == 0) return;
        mixSubImpact(mixed, (int) (0.015f * rate), rate, 5200.0);
        long rng = 0x9E3779B97F4A7C15L;
        for (int i = 0; i < starts.length; i++) {
            float st = starts[i];
            float dur = (durs != null && i < durs.length) ? durs[i] : 2.5f;
            String rec = (sceneRecipes != null && i < sceneRecipes.size() && sceneRecipes.get(i) != null) ? sceneRecipes.get(i) : "";

            if (i > 0) {
                int cutIdx = (int) (st * rate);
                int halfWin = (int) (0.14f * rate);
                int s0 = Math.max(0, cutIdx - halfWin);
                int s1 = Math.min(mixed.length - 1, cutIdx + halfWin);
                double lp = 0.0;
                for (int k = s0; k <= s1; k++) {
                    double rel = (k - cutIdx) / (double) Math.max(1, halfWin);
                    double env = Math.exp(-rel * rel * 3.8);
                    rng = rng * 6364136223846793005L + 1442695040888963407L;
                    double noise = ((rng >>> 33) / (double) (1L << 31)) - 1.0;
                    lp = lp * 0.80 + noise * 0.20;
                    double sweep = Math.sin(2.0 * Math.PI * (180.0 + 460.0 * (1.0 - Math.abs(rel))) * (k - s0) / (double) rate);
                    addSfxSample(mixed, k, (lp * 0.68 + sweep * 0.32) * env * 4600.0);
                }
                mixSubImpact(mixed, cutIdx, rate, 4600.0);
            }

            mixUiPop(mixed, (int) ((st + 0.09f) * rate), rate, 320.0, 920.0, 3200.0);
            if ("social_follow_cta".equals(rec)) {
                mixUiPop(mixed, (int) ((st + dur * 0.38f) * rate), rate, 280.0, 740.0, 3600.0);
                mixChime(mixed, (int) ((st + dur * 0.43f) * rate), rate, 2400.0);
                for (int t = 0; t < 4; t++) {
                    mixTickClick(mixed, (int) ((st + dur * (0.58f + t * 0.07f)) * rate), rate, 1400.0 + t * 90.0, 2100.0);
                }
            } else if ("dot_matrix_100".equals(rec) || "metric_counter".equals(rec) || "progress_ring".equals(rec) || "growth_bar_chart".equals(rec)) {
                for (int t = 0; t < 5; t++) {
                    mixTickClick(mixed, (int) ((st + 0.18f + t * 0.13f) * rate), rate, 920.0 + t * 140.0, 2000.0);
                }
            } else if ("terminal_code".equals(rec) || "bento_stagger".equals(rec)) {
                for (int t = 0; t < 5; t++) {
                    mixTickClick(mixed, (int) ((st + 0.22f + t * 0.15f) * rate), rate, 1280.0 + (t % 2) * 160.0, 1800.0);
                }
            } else if ("warning_hazard".equals(rec)) {
                mixUiPop(mixed, (int) ((st + 0.26f) * rate), rate, 580.0, 390.0, 3400.0);
            }
        }
    }

    private static double[][] getChordsForMood(int mood) {
        if (mood == 2) {
            return new double[][]{
                {261.63, 329.63, 392.00},
                {293.66, 369.99, 440.00},
                {329.63, 392.00, 493.88},
                {220.00, 261.63, 329.63}
            };
        }
        if (mood == 3) {
            return new double[][]{
                {130.81, 196.00, 261.63, 311.13},
                {116.54, 174.61, 233.08, 293.66},
                {103.83, 155.56, 207.65, 261.63},
                {98.00, 146.83, 196.00, 246.94}
            };
        }
        return new double[][]{
            {220.00, 261.63, 329.63, 392.00},
            {174.61, 220.00, 261.63, 349.23},
            {196.00, 246.94, 293.66, 392.00},
            {164.81, 196.00, 246.94, 329.63}
        };
    }

    public static void encodeAndMuxAudio(
        short[] samples44k,
        MediaMuxer muxer,
        int audioTrackIndex,
        MediaCodec encoder
    ) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int cursor = 0;
        boolean inputDone = false;
        boolean outputDone = false;
        long totalSamples = samples44k.length;

        while (!outputDone) {
            if (!inputDone) {
                int inIdx = encoder.dequeueInputBuffer(10000);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = encoder.getInputBuffer(inIdx);
                    inBuf.clear();
                    int maxShorts = inBuf.remaining() / 2;
                    int remain = (int) (totalSamples - cursor);
                    if (remain <= 0) {
                        long pts = (cursor * 1_000_000L) / VoiceSynthEngine.TARGET_RATE;
                        encoder.queueInputBuffer(inIdx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        int count = Math.min(maxShorts, remain);
                        long pts = (cursor * 1_000_000L) / VoiceSynthEngine.TARGET_RATE;
                        inBuf.order(ByteOrder.LITTLE_ENDIAN);
                        for (int i = 0; i < count; i++) {
                            inBuf.putShort(samples44k[cursor++]);
                        }
                        encoder.queueInputBuffer(inIdx, 0, count * 2, pts, 0);
                    }
                }
            }

            int outIdx = encoder.dequeueOutputBuffer(info, 10000);
            if (outIdx >= 0) {
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0 && audioTrackIndex >= 0) {
                    ByteBuffer outBuf = encoder.getOutputBuffer(outIdx);
                    outBuf.position(info.offset);
                    outBuf.limit(info.offset + info.size);
                    muxer.writeSampleData(audioTrackIndex, outBuf, info);
                }
                encoder.releaseOutputBuffer(outIdx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputDone = true;
                }
            } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone) {
                // Keep waiting briefly until EOS
            }
        }
    }

    public static MediaFormat createAacFormat() {
        MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, VoiceSynthEngine.TARGET_RATE, 1);
        fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, 96000);
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
        return fmt;
    }
}
