package com.israil.jarvisos.media;

import android.content.Context;
import android.util.Log;
import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Offline Neural TTS Engine powered by k2-fsa/sherpa-onnx v2.0.4 (Piper VITS INT8 & Kokoro-82M Multi-Lang INT8).
 * Downloads official release .tar.bz2 packs on-demand into app filesDir/offline_tts and runs 100% locally on CPU.
 */
public final class OfflineSherpaTts {

    private static final String TAG = "OfflineSherpaTts";
    private static final String BASE_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/";

    public interface ProgressCallback {
        void onProgress(int pct, String stage);
    }

    public static final class PackSpec {
        public final String id;
        public final String label;
        public final String archiveName;
        public final String dirName;
        public final String modelFile;
        public final String voicesFile;
        public final boolean isKokoro;
        public final int defaultSid;
        public final int sizeMb;
        public final boolean female;

        PackSpec(String id, String label, String archiveName, String dirName, String modelFile,
                 String voicesFile, boolean isKokoro, int defaultSid, int sizeMb, boolean female) {
            this.id = id;
            this.label = label;
            this.archiveName = archiveName;
            this.dirName = dirName;
            this.modelFile = modelFile;
            this.voicesFile = voicesFile;
            this.isKokoro = isKokoro;
            this.defaultSid = defaultSid;
            this.sizeMb = sizeMb;
            this.female = female;
        }
    }

    public static final PackSpec[] PACKS = new PackSpec[]{
            new PackSpec(
                    "piper_rohan",
                    "Piper Hindi Rohan (Male INT8)",
                    "vits-piper-hi_IN-rohan-medium-int8.tar.bz2",
                    "vits-piper-hi_IN-rohan-medium-int8",
                    "hi_IN-rohan-medium.onnx",
                    "",
                    false,
                    0,
                    20,
                    false
            ),
            new PackSpec(
                    "piper_priyamvada",
                    "Piper Hindi Priyamvada (Female INT8)",
                    "vits-piper-hi_IN-priyamvada-medium-int8.tar.bz2",
                    "vits-piper-hi_IN-priyamvada-medium-int8",
                    "hi_IN-priyamvada-medium.onnx",
                    "",
                    false,
                    0,
                    20,
                    true
            ),
            new PackSpec(
                    "piper_pratham",
                    "Piper Hindi Pratham (Fast INT8)",
                    "vits-piper-hi_IN-pratham-medium-int8.tar.bz2",
                    "vits-piper-hi_IN-pratham-medium-int8",
                    "hi_IN-pratham-medium.onnx",
                    "",
                    false,
                    0,
                    20,
                    false
            ),
            new PackSpec(
                    "kokoro_omega",
                    "Kokoro-82M Hindi Male (hm_omega)",
                    "kokoro-int8-multi-lang-v1_1.tar.bz2",
                    "kokoro-int8-multi-lang-v1_1",
                    "model.int8.onnx",
                    "voices.bin",
                    true,
                    33,
                    140,
                    false
            ),
            new PackSpec(
                    "kokoro_alpha",
                    "Kokoro-82M Hindi Female (hf_alpha)",
                    "kokoro-int8-multi-lang-v1_1.tar.bz2",
                    "kokoro-int8-multi-lang-v1_1",
                    "model.int8.onnx",
                    "voices.bin",
                    true,
                    31,
                    140,
                    true
            )
    };

    private static final Object LOCK = new Object();
    private static OfflineTts sCachedTts = null;
    private static String sCachedDirKey = "";

    private OfflineSherpaTts() {}

    public static PackSpec findPack(String packId) {
        if (packId == null) return PACKS[0];
        String norm = packId.trim().toLowerCase(Locale.US);
        for (PackSpec p : PACKS) {
            if (p.id.equals(norm)) return p;
        }
        return PACKS[0];
    }

    public static boolean isExplicitOfflineProvider(String ttsProvider) {
        if (ttsProvider == null) return false;
        String m = ttsProvider.trim().toLowerCase(Locale.US);
        return m.startsWith("sherpa") || m.startsWith("piper") || m.startsWith("kokoro") || "offline_neural".equals(m);
    }

    private static boolean wantsFemaleVoice(String elevenVoiceId, String edgeVoiceName) {
        String e = edgeVoiceName == null ? "" : edgeVoiceName.toLowerCase(Locale.US);
        if (e.contains("swara") || e.contains("neerja") || e.contains("kore") || e.contains("aoede") || e.contains("female") || e.contains("priyamvada")) {
            return true;
        }
        return false;
    }

    public static PackSpec resolvePack(Context ctx, String ttsProvider, String elevenVoiceId, String edgeVoiceName, boolean allowDownload) {
        String m = ttsProvider == null ? "" : ttsProvider.trim().toLowerCase(Locale.US);
        boolean female = wantsFemaleVoice(elevenVoiceId, edgeVoiceName);

        if (m.contains("kokoro")) {
            if (m.contains("alpha") || m.contains("female") || (female && !m.contains("omega") && !m.contains("male"))) {
                return findPack("kokoro_alpha");
            }
            return findPack("kokoro_omega");
        }
        if (m.contains("priyamvada")) return findPack("piper_priyamvada");
        if (m.contains("pratham")) return findPack("piper_pratham");
        if (m.contains("rohan")) return findPack("piper_rohan");
        if (m.startsWith("sherpa") || m.startsWith("piper") || "offline_neural".equals(m)) {
            if (allowDownload) {
                return female ? findPack("piper_priyamvada") : findPack("piper_rohan");
            }
        }

        // Check already installed packs in gender preference order
        if (ctx != null) {
            if (female) {
                if (isPackInstalled(ctx, "piper_priyamvada")) return findPack("piper_priyamvada");
                if (isPackInstalled(ctx, "kokoro_alpha")) return findPack("kokoro_alpha");
            } else {
                if (isPackInstalled(ctx, "piper_rohan")) return findPack("piper_rohan");
                if (isPackInstalled(ctx, "kokoro_omega")) return findPack("kokoro_omega");
                if (isPackInstalled(ctx, "piper_pratham")) return findPack("piper_pratham");
            }
            for (PackSpec p : PACKS) {
                if (isPackInstalled(ctx, p.id)) return p;
            }
        }
        return female ? findPack("piper_priyamvada") : findPack("piper_rohan");
    }

    public static File getBaseRoot(Context ctx) {
        return new File(ctx.getFilesDir(), "offline_tts");
    }

    private static File resolvePackDir(Context ctx, PackSpec spec) {
        File primary = new File(getBaseRoot(ctx), spec.dirName);
        if (hasValidModelFiles(primary, spec)) return primary;
        File ext = new File("/sdcard/Download/jarvis_offline_tts", spec.dirName);
        if (hasValidModelFiles(ext, spec)) return ext;
        return primary;
    }

    private static boolean hasValidModelFiles(File dir, PackSpec spec) {
        if (dir == null || !dir.isDirectory()) return false;
        File model = new File(dir, spec.modelFile);
        File tokens = new File(dir, "tokens.txt");
        if (!model.isFile() || model.length() < 500_000L || !tokens.isFile() || tokens.length() < 16L) {
            return false;
        }
        if (spec.isKokoro) {
            File voices = new File(dir, spec.voicesFile);
            if (!voices.isFile() || voices.length() < 10_000L) return false;
        }
        return true;
    }

    public static boolean isPackInstalled(Context ctx, String packId) {
        if (ctx == null) return false;
        PackSpec spec = findPack(packId);
        return hasValidModelFiles(resolvePackDir(ctx, spec), spec);
    }

    public static String getStatusJson(Context ctx) {
        JSONObject root = new JSONObject();
        JSONArray arr = new JSONArray();
        boolean anyInstalled = false;
        try {
            for (PackSpec p : PACKS) {
                boolean inst = isPackInstalled(ctx, p.id);
                if (inst) anyInstalled = true;
                arr.put(new JSONObject()
                        .put("id", p.id)
                        .put("label", p.label)
                        .put("size_mb", p.sizeMb)
                        .put("engine", p.isKokoro ? "kokoro" : "piper")
                        .put("female", p.female)
                        .put("installed", inst));
            }
            root.put("ok", true)
                    .put("any_installed", anyInstalled)
                    .put("packs", arr);
        } catch (Exception e) {
            try {
                root.put("ok", false).put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
        }
        return root.toString();
    }

    public static File ensurePackInstalled(Context ctx, String packId, boolean allowDownload, ProgressCallback cb) {
        if (ctx == null) return null;
        PackSpec spec = findPack(packId);
        File existing = resolvePackDir(ctx, spec);
        if (hasValidModelFiles(existing, spec)) {
            return existing;
        }
        if (!allowDownload) return null;

        File root = getBaseRoot(ctx);
        if (!root.exists() && !root.mkdirs()) return null;

        File partFile = new File(root, spec.archiveName + ".part");
        File stageDir = new File(root, ".stage_" + spec.dirName);
        HttpURLConnection conn = null;
        try {
            if (cb != null) cb.onProgress(5, "Connecting to download " + spec.label + "...");
            String dlUrl = BASE_URL + spec.archiveName;
            for (int hop = 0; hop < 5; hop++) {
                conn = (HttpURLConnection) new URL(dlUrl).openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(45000);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", "JarvisOS/8.0");
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (loc == null || loc.trim().isEmpty()) break;
                    dlUrl = loc.trim();
                    continue;
                }
                break;
            }
            if (conn == null || conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) {
                return null;
            }
            long totalLen = conn.getContentLengthLong();
            long readBytes = 0L;
            int lastReportedPct = 5;
            try (InputStream in = conn.getInputStream();
                 BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(partFile), 65536)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                    readBytes += n;
                    if (cb != null && totalLen > 0) {
                        int pct = 8 + (int) ((readBytes * 72L) / totalLen);
                        if (pct >= lastReportedPct + 4) {
                            lastReportedPct = pct;
                            long mbDone = readBytes / (1024L * 1024L);
                            long mbTot = Math.max(1L, totalLen / (1024L * 1024L));
                            cb.onProgress(Math.min(80, pct), "Downloading " + spec.label + " (" + mbDone + "/" + mbTot + " MB)");
                        }
                    }
                }
            }
            if (!partFile.isFile() || partFile.length() < 1_000_000L) {
                return null;
            }

            if (cb != null) cb.onProgress(84, "Unpacking neural voice archive...");
            deleteRecursively(stageDir);
            stageDir.mkdirs();
            TarBz2Extractor.extractTarBz2(partFile, stageDir);

            File extracted = new File(stageDir, spec.dirName);
            if (!hasValidModelFiles(extracted, spec)) {
                // Handle archives that extract directly or one level deeper
                if (hasValidModelFiles(stageDir, spec)) {
                    extracted = stageDir;
                } else {
                    File[] kids = stageDir.listFiles();
                    if (kids != null) {
                        for (File k : kids) {
                            if (k.isDirectory() && hasValidModelFiles(k, spec)) {
                                extracted = k;
                                break;
                            }
                        }
                    }
                }
            }
            if (!hasValidModelFiles(extracted, spec)) {
                return null;
            }

            File finalDir = new File(root, spec.dirName);
            if (extracted != finalDir) {
                deleteRecursively(finalDir);
                if (!extracted.renameTo(finalDir)) {
                    return null;
                }
            }
            if (cb != null) cb.onProgress(100, spec.label + " ready offline!");
            return finalDir;
        } catch (Exception e) {
            Log.w(TAG, "ensurePackInstalled error: " + e.getMessage());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
            if (partFile.exists()) partFile.delete();
            deleteRecursively(stageDir);
        }
    }

    public static short[] synthesize24kPcm(Context ctx, String ttsProvider, String elevenVoiceId,
                                           String edgeVoiceName, int speechRatePct, String rawText,
                                           boolean allowDownload) {
        if (ctx == null || rawText == null) return null;
        String clean = rawText.replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) return null;

        PackSpec spec = resolvePack(ctx, ttsProvider, elevenVoiceId, edgeVoiceName, allowDownload);
        File modelDir = ensurePackInstalled(ctx, spec.id, allowDownload, null);
        if (modelDir == null || !hasValidModelFiles(modelDir, spec)) {
            return null;
        }

        float speed = Math.max(0.70f, Math.min(1.45f, speechRatePct / 100.0f));
        List<String> chunks = splitSentences(clean, 210);
        if (chunks.isEmpty()) return null;

        synchronized (LOCK) {
            try {
                OfflineTts tts = getOrCreateTts(modelDir, spec);
                if (tts == null) return null;
                int numSpk = Math.max(1, tts.numSpeakers());
                int sid = Math.max(0, Math.min(numSpk - 1, spec.defaultSid));

                List<short[]> segments = new ArrayList<>();
                int totalSamples = 0;
                int gapSamples = (int) (NeuralTtsEngine.SAMPLE_RATE * 0.08f);

                for (int i = 0; i < chunks.size(); i++) {
                    String piece = chunks.get(i);
                    GeneratedAudio ga = tts.generate(piece, sid, speed);
                    if (ga == null || ga.getSamples() == null || ga.getSamples().length < 80) {
                        continue;
                    }
                    short[] resampled = floatTo24kPcm(ga.getSamples(), ga.getSampleRate());
                    if (resampled.length > 0) {
                        segments.add(resampled);
                        totalSamples += resampled.length + (i < chunks.size() - 1 ? gapSamples : 0);
                    }
                }

                if (totalSamples < 800) return null;
                short[] out = new short[totalSamples];
                int pos = 0;
                for (int i = 0; i < segments.size(); i++) {
                    short[] seg = segments.get(i);
                    System.arraycopy(seg, 0, out, pos, seg.length);
                    pos += seg.length;
                    if (i < segments.size() - 1) pos += gapSamples;
                }
                return out;
            } catch (Throwable t) {
                Log.w(TAG, "Sherpa synthesis failed: " + t.getMessage());
                releaseCachedLocked();
                return null;
            }
        }
    }

    private static OfflineTts getOrCreateTts(File modelDir, PackSpec spec) {
        String key = modelDir.getAbsolutePath() + "::" + (spec.isKokoro ? "kokoro" : "vits");
        if (sCachedTts != null && key.equals(sCachedDirKey)) {
            return sCachedTts;
        }
        releaseCachedLocked();

        File modelFile = new File(modelDir, spec.modelFile);
        File tokensFile = new File(modelDir, "tokens.txt");
        File espeakDir = new File(modelDir, "espeak-ng-data");
        String dataDirStr = espeakDir.isDirectory() ? espeakDir.getAbsolutePath() : "";

        OfflineTtsModelConfig modelCfg = new OfflineTtsModelConfig();
        modelCfg.setNumThreads(2);
        modelCfg.setDebug(false);
        modelCfg.setProvider("cpu");

        if (spec.isKokoro) {
            OfflineTtsKokoroModelConfig kokoro = new OfflineTtsKokoroModelConfig();
            kokoro.setModel(modelFile.getAbsolutePath());
            kokoro.setVoices(new File(modelDir, spec.voicesFile).getAbsolutePath());
            kokoro.setTokens(tokensFile.getAbsolutePath());
            kokoro.setDataDir(dataDirStr);
            kokoro.setLexicon(collectLexicons(modelDir));
            kokoro.setLang("hi");
            kokoro.setDictDir("");
            kokoro.setLengthScale(1.0f);
            modelCfg.setKokoro(kokoro);
        } else {
            OfflineTtsVitsModelConfig vits = new OfflineTtsVitsModelConfig();
            vits.setModel(modelFile.getAbsolutePath());
            vits.setLexicon("");
            vits.setTokens(tokensFile.getAbsolutePath());
            vits.setDataDir(dataDirStr);
            vits.setDictDir("");
            vits.setNoiseScale(0.667f);
            vits.setNoiseScaleW(0.8f);
            vits.setLengthScale(1.0f);
            modelCfg.setVits(vits);
        }

        OfflineTtsConfig cfg = new OfflineTtsConfig();
        cfg.setModel(modelCfg);
        cfg.setRuleFsts("");
        cfg.setRuleFars("");
        cfg.setMaxNumSentences(2);
        cfg.setSilenceScale(0.25f);

        OfflineTts tts = new OfflineTts(null, cfg);
        sCachedTts = tts;
        sCachedDirKey = key;
        return tts;
    }

    private static String collectLexicons(File modelDir) {
        File[] files = modelDir.listFiles();
        if (files == null) return "";
        StringBuilder sb = new StringBuilder();
        for (File f : files) {
            String n = f.getName().toLowerCase(Locale.US);
            if (f.isFile() && n.startsWith("lexicon") && n.endsWith(".txt")) {
                if (sb.length() > 0) sb.append(",");
                sb.append(f.getAbsolutePath());
            }
        }
        return sb.toString();
    }

    private static void releaseCachedLocked() {
        if (sCachedTts != null) {
            try {
                sCachedTts.release();
            } catch (Throwable ignored) {}
            sCachedTts = null;
        }
        sCachedDirKey = "";
    }

    private static List<String> splitSentences(String text, int maxLen) {
        List<String> out = new ArrayList<>();
        String[] parts = text.split("(?<=[.!?।\\n])\\s+");
        StringBuilder cur = new StringBuilder();
        for (String p : parts) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            if (t.length() > maxLen) {
                if (cur.length() > 0) {
                    out.add(cur.toString().trim());
                    cur.setLength(0);
                }
                int start = 0;
                while (start < t.length()) {
                    int end = Math.min(t.length(), start + maxLen);
                    if (end < t.length()) {
                        int sp = t.lastIndexOf(' ', end);
                        if (sp > start + 40) end = sp;
                    }
                    String sub = t.substring(start, end).trim();
                    if (!sub.isEmpty()) out.add(sub);
                    start = end;
                }
                continue;
            }
            if (cur.length() + t.length() + 1 > maxLen && cur.length() > 0) {
                out.add(cur.toString().trim());
                cur.setLength(0);
            }
            if (cur.length() > 0) cur.append(' ');
            cur.append(t);
        }
        if (cur.length() > 0) out.add(cur.toString().trim());
        return out;
    }

    private static short[] floatTo24kPcm(float[] samples, int srcRate) {
        int sr = srcRate > 4000 ? srcRate : NeuralTtsEngine.SAMPLE_RATE;
        int targetLen = sr == NeuralTtsEngine.SAMPLE_RATE
                ? samples.length
                : Math.max(1, (int) Math.round((samples.length * (double) NeuralTtsEngine.SAMPLE_RATE) / sr));

        float peak = 0.01f;
        for (float v : samples) {
            float av = Math.abs(v);
            if (av > peak) peak = av;
        }
        float gain = peak < 0.72f ? Math.min(2.2f, 0.88f / peak) : (peak > 1.0f ? 0.96f / peak : 1.0f);

        short[] out = new short[targetLen];
        if (sr == NeuralTtsEngine.SAMPLE_RATE) {
            for (int i = 0; i < targetLen; i++) {
                float v = samples[i] * gain;
                out[i] = (short) Math.max(-32767, Math.min(32767, Math.round(v * 32767f)));
            }
            return out;
        }

        double ratio = (double) (samples.length - 1) / Math.max(1, targetLen - 1);
        for (int i = 0; i < targetLen; i++) {
            double idx = i * ratio;
            int i0 = (int) idx;
            int i1 = Math.min(samples.length - 1, i0 + 1);
            float frac = (float) (idx - i0);
            float v = (samples[i0] * (1f - frac) + samples[i1] * frac) * gain;
            out[i] = (short) Math.max(-32767, Math.min(32767, Math.round(v * 32767f)));
        }
        return out;
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        f.delete();
    }
}
