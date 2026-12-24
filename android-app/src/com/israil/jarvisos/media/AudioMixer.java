package com.israil.jarvisos.media;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/**
 * Pure Java procedural background music synthesizer, voice-ducking mixer,
 * per-frame energy extractor, and AAC audio track encoder.
 */
public class AudioMixer {

    public static class TimelineAudio {
        public short[] mixed44k;
        public float[] sceneStartSec;
        public float[] sceneDurSec;
        public float totalDurationSec;
        public float[] frameEnergy;
    }

    public static TimelineAudio buildTimeline(List<VoiceSynthEngine.SceneAudio> scenes, int bgmMood, int targetDurationSec, int fps) {
        return buildTimeline(scenes, bgmMood, targetDurationSec, fps, null);
    }

    public static TimelineAudio buildTimeline(List<VoiceSynthEngine.SceneAudio> scenes, int bgmMood, int targetDurationSec, int fps, short[] customMusic44k) {
        return buildTimeline(scenes, bgmMood, targetDurationSec, fps, customMusic44k, null);
    }

    public static TimelineAudio buildTimeline(List<VoiceSynthEngine.SceneAudio> scenes, int bgmMood, int targetDurationSec, int fps, short[] customMusic44k, float[] sceneWeights) {
        int count = scenes.size();
        float[] starts = new float[count];
        float[] durs = new float[count];

        float rawTotal = 0f;
        for (int i = 0; i < count; i++) {
            rawTotal += scenes.get(i).durationSec;
        }

        float minTarget = Math.max(8f, (float) targetDurationSec);
        float finalTotal = Math.max(rawTotal, minTarget);
        float totalExtra = Math.max(0f, finalTotal - rawTotal);
        float weightSum = 0f;
        if (sceneWeights != null && sceneWeights.length == count) {
            for (float w : sceneWeights) weightSum += Math.max(0.1f, w);
        }

        int totalSamples = (int) (finalTotal * VoiceSynthEngine.TARGET_RATE);
        short[] mixed = new short[totalSamples];

        float cursor = 0f;
        for (int i = 0; i < count; i++) {
            starts[i] = cursor;
            short[] s = scenes.get(i).samples44k;
            float share = (weightSum > 0f && sceneWeights != null)
                    ? (totalExtra * (Math.max(0.1f, sceneWeights[i]) / weightSum))
                    : (totalExtra / Math.max(1, count));
            float dur = scenes.get(i).durationSec + share;
            durs[i] = dur;

            int offset = (int) (cursor * VoiceSynthEngine.TARGET_RATE);
            int copyLen = Math.min(s.length, totalSamples - offset);
            for (int k = 0; k < copyLen; k++) {
                mixed[offset + k] = s[k];
            }
            cursor += dur;
        }

        // Compute voice-driven RMS energy before music mix so character lip-sync follows dialogue cleanly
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
            double normScale = 22000.0 / peak;
            if (normScale < 0.45) normScale = 0.45;
            if (normScale > 2.4) normScale = 2.4;

            double duckEnv = 0.0;
            int xfade = Math.min(8820, mLen / 8); // 0.2s crossfade on loop wrap
            for (int i = 0; i < totalSamples; i++) {
                double t = i / (double) VoiceSynthEngine.TARGET_RATE;
                double voiceMag = Math.abs((int) mixed[i]) / 32768.0;
                double alpha = (voiceMag > duckEnv) ? 0.0025 : 0.00018;
                duckEnv += alpha * (voiceMag - duckEnv);
                double musicGain = (duckEnv > 0.035) ? 0.18 : 0.56;

                int idx = i % mLen;
                double mVal = customMusic44k[idx];
                if (idx >= mLen - xfade && i + xfade < totalSamples) {
                    double frac = (mLen - idx) / (double) xfade;
                    mVal = mVal * frac + customMusic44k[(idx + xfade) % mLen] * (1.0 - frac);
                }

                double fade = 1.0;
                if (t < 0.35) fade = t / 0.35;
                else if (finalTotal - t < 0.7) fade = Math.max(0.0, (finalTotal - t) / 0.7);

                double songSample = mVal * normScale * musicGain * fade;
                double sum = mixed[i] * 0.96 + songSample;
                if (sum > 32760) sum = 32760;
                if (sum < -32760) sum = -32760;
                mixed[i] = (short) sum;
            }
        } else if (bgmMood > 0) {
            // Synthesize procedural BGM with dynamic voice ducking
            double[][] chords = getChordsForMood(bgmMood);
            double tempo = (bgmMood == 2) ? 2.0 : (bgmMood == 3 ? 0.5 : 1.0);
            for (int i = 0; i < totalSamples; i++) {
                double t = i / (double) VoiceSynthEngine.TARGET_RATE;
                int voiceVal = Math.abs((int) mixed[i]);
                double bgmGain = voiceVal > 900 ? 0.14 : 0.34;

                int chordIdx = ((int) (t * tempo * 0.5)) % chords.length;
                double[] ch = chords[chordIdx];
                double pad = 0.0;
                for (double f : ch) {
                    pad += Math.sin(2.0 * Math.PI * f * t);
                }
                pad /= ch.length;

                // Soft pulse beat for Lo-Fi / Upbeat
                double beatPhase = (t * tempo) % 1.0;
                double kick = (bgmMood == 2 || bgmMood == 1)
                    ? Math.exp(-beatPhase * 18.0) * Math.sin(2.0 * Math.PI * (90.0 - 45.0 * beatPhase) * beatPhase) * 0.35
                    : 0.0;

                // Fade in & fade out gently
                double fade = 1.0;
                if (t < 0.4) fade = t / 0.4;
                else if (finalTotal - t < 0.7) fade = Math.max(0.0, (finalTotal - t) / 0.7);

                double bgmSample = (pad * 0.35 + kick) * 9000.0 * bgmGain * fade;
                double sum = mixed[i] * 0.95 + bgmSample;
                // Soft limiter
                if (sum > 32760) sum = 32760;
                if (sum < -32760) sum = -32760;
                mixed[i] = (short) sum;
            }
        }

        // If no voiceover exists at a frame, add gentle song pulse to equalizer energy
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
        return ta;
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
