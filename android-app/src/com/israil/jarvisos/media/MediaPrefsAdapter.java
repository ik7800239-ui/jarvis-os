package com.israil.jarvisos.media;

import com.israil.jarvisos.JarvisDbHelper;

/**
 * Adapter bridging the JarvisOS SQLite settings/secrets store cleanly into the
 * media rendering, script synthesis, TTS, and video-provider engines.
 */
public class MediaPrefsAdapter {
    public final JarvisDbHelper db;

    public MediaPrefsAdapter(JarvisDbHelper db) {
        this.db = db;
    }

    public int getAspect() {
        try { return Integer.parseInt(db.getSetting("media_aspect", "0")); } catch (Exception e) { return 0; }
    }

    public void setAspect(int v) {
        db.setSetting("media_aspect", String.valueOf(v));
    }

    public int getBgm() {
        try { return Integer.parseInt(db.getSetting("media_bgm", "1")); } catch (Exception e) { return 1; }
    }

    public int getContentFormat() {
        try { return Integer.parseInt(db.getSetting("media_format", "0")); } catch (Exception e) { return 0; }
    }

    public void setContentFormat(int f) {
        db.setSetting("media_format", String.valueOf(f));
    }

    public String getCustomScriptJson() {
        return db.getSetting("media_last_script_json", "");
    }

    public void setCustomScriptJson(String j) {
        db.setSetting("media_last_script_json", j == null ? "" : j);
    }

    public int getDurationSec() {
        try { return Math.max(8, Math.min(90, Integer.parseInt(db.getSetting("media_duration_sec", "16")))); }
        catch (Exception e) { return 16; }
    }

    public void setDurationSec(int sec) {
        db.setSetting("media_duration_sec", String.valueOf(Math.max(8, Math.min(90, sec))));
    }

    public int getEpisodeIndex() {
        try { return Integer.parseInt(db.getSetting("media_episode_idx", "0")); } catch (Exception e) { return 0; }
    }

    public int nextEpisodeIndex(int bankSize) {
        int next = (getEpisodeIndex() + 1) % Math.max(1, bankSize);
        db.setSetting("media_episode_idx", String.valueOf(next));
        return next;
    }

    public String getLang() {
        String l = db.getSetting("ai_reply_language", "english").toLowerCase();
        return (l.contains("hi") || l.contains("hinglish")) ? "hi" : "en";
    }

    public int getTheme() {
        try { return Integer.parseInt(db.getSetting("media_theme", "5")); } catch (Exception e) { return 5; }
    }

    public void setTheme(int t) {
        db.setSetting("media_theme", String.valueOf(t));
    }

    public String getSelectedSongName() {
        return db.getSetting("media_song_name", "");
    }

    public String getSelectedSongSource() {
        return db.getSetting("media_song_source", "");
    }

    public int getTtsPitchPct() {
        try { return Integer.parseInt(db.getSetting("tts_pitch_pct", "100")); } catch (Exception e) { return 100; }
    }

    public int getTtsSpeedPct() {
        try { return Integer.parseInt(db.getSetting("tts_speed_pct", "102")); } catch (Exception e) { return 102; }
    }

    public String getVideoProvider() {
        return db.getSetting("video_provider", "auto_cascade");
    }

    public boolean hasGoogleFlowCookies() {
        if (com.israil.jarvisos.GeckoBrowserEngine.hasCookieInVault(db, "labs.google", "")) return true;
        try {
            String p = db.getSetting("browser_profiles_json", "");
            return p != null && p.toLowerCase(java.util.Locale.US).contains("labs.google");
        } catch (Exception ignored) {
            return false;
        }
    }

    public String getActiveAiProvider() {
        return db.getSetting("active_provider", "auto");
    }

    public java.util.List<String> getGeminiKeyPool() {
        java.util.List<String> out = new java.util.ArrayList<>();
        String raw = db.getSecret("api_key:gemini");
        if (raw != null && !raw.trim().isEmpty()) {
            for (String s : raw.split("[,\\n]+")) {
                String t = s.trim();
                if (!t.isEmpty()) out.add(t);
            }
        }
        return out;
    }

    public java.util.List<String> getReadyGeminiKeyPool() {
        return getGeminiKeyPool();
    }

    public String getTtsProvider() {
        String p = db.getSetting("tts_provider", "auto_neural");
        if (p == null || p.trim().isEmpty() || "auto".equalsIgnoreCase(p.trim())) return "auto_neural";
        return p.trim();
    }

    public void setTtsProvider(String p) {
        db.setSetting("tts_provider", p == null ? "auto_neural" : p.trim());
    }

    public String getElevenLabsKey() {
        return db.getSecret("plat:elevenlabs");
    }

    public void setElevenLabsKey(String key) {
        db.setSecret("plat:elevenlabs", key == null ? "" : key.trim());
    }

    public String getElevenLabsVoiceId() {
        String v = db.getSetting("elevenlabs_voice_id", "K24eC7JpUgk8zMtQYrpV");
        if (v == null || v.trim().isEmpty() || "21m00Tcm4TlvDq8ikWAM".equals(v.trim())) {
            return "K24eC7JpUgk8zMtQYrpV"; // Viraj AI Narration Voice (Default)
        }
        return v.trim();
    }

    public void setElevenLabsVoiceId(String voiceId) {
        db.setSetting("elevenlabs_voice_id", (voiceId == null || voiceId.trim().isEmpty())
                ? "K24eC7JpUgk8zMtQYrpV" : voiceId.trim());
    }

    public String getOpenAiTtsKey() {
        return db.getSecret("api_key:openai");
    }

    public String getOpenAiTtsVoice() {
        return db.getSetting("openai_tts_voice", "onyx");
    }

    public String getGoogleCloudApiKey() {
        String k = db.getSecret("plat:google_cloud");
        return k.isEmpty() ? db.getSecret("api_key:gemini") : k;
    }

    public String getJarvisVoiceName() {
        String v = db.getSetting("jarvis_voice_name", "hi-IN-MadhurNeural");
        if (v == null || v.trim().isEmpty() || v.startsWith("en-IN-Chirp3-HD-")) {
            return "en".equals(getLang()) ? "en-IN-PrabhatNeural" : "hi-IN-MadhurNeural";
        }
        return v.trim();
    }

    public void setJarvisVoiceName(String name) {
        db.setSetting("jarvis_voice_name", (name == null || name.trim().isEmpty())
                ? "hi-IN-MadhurNeural" : name.trim());
    }

    public String getEffectiveEdgeVoice() {
        String v = getJarvisVoiceName();
        if (v.endsWith("Neural")) return v;
        String elId = getElevenLabsVoiceId();
        if ("7b9mYhmnp0y2qSH1FnBL".equals(elId)) return "hi-IN-MadhurNeural";
        if ("nwuvEDGFwpyogO4zlBHp".equals(elId)) return "hi-IN-SwaraNeural";
        return "en".equals(getLang()) ? "en-IN-PrabhatNeural" : "hi-IN-MadhurNeural";
    }

    public String getGeminiPrebuiltVoice() {
        String v = db.getSetting("jarvis_voice_name", "Charon");
        if (v != null) {
            String low = v.trim().toLowerCase(java.util.Locale.US);
            if (low.contains("swara") || low.contains("neerja") || low.contains("kore")) return "Kore";
            if (low.contains("puck")) return "Puck";
            if (low.contains("fenrir")) return "Fenrir";
            if (low.contains("aoede")) return "Aoede";
            if (low.contains("zephyr")) return "Zephyr";
        }
        return "Charon";
    }

    public String getVeoModel() {
        return db.getSetting("veo_model", "veo-2.0-generate-001");
    }

    public String getPexelsKey() {
        return db.getSecret("plat:pexels");
    }

    public String getPixabayKey() {
        return db.getSecret("plat:pixabay");
    }

    public String getKlipyKey() {
        String s = db.getSecret("plat:klipy");
        return s.isEmpty() ? db.getSetting("klipy_api_key", "") : s;
    }

    public String getGiphyKey() {
        String s = db.getSecret("plat:giphy");
        return s.isEmpty() ? db.getSetting("giphy_api_key", "") : s;
    }

    public String getHfVideoToken() {
        String k = db.getSecret("api_key:huggingface");
        return k.isEmpty() ? db.getSecret("plat:huggingface") : k;
    }

    public String getHfVideoModel() {
        String m = db.getSetting("hf_video_model", "Wan-AI/Wan2.1-T2V-1.3B");
        if (m == null || m.trim().isEmpty() || "ali-vilab/text-to-video-ms-1.7b".equals(m.trim())) {
            return "Wan-AI/Wan2.1-T2V-1.3B";
        }
        return m.trim();
    }

    public String getFalKey() {
        String s = db.getSecret("plat:fal");
        if (s.isEmpty()) s = db.getSetting("fal_api_key", "");
        if (s.isEmpty()) s = db.getSecret("mcp_token:fal");
        // OAuth JWT tokens (2 dots) belong to mcp.fal.ai JSON-RPC, not queue.fal.run Key header
        if (s != null && s.split("\\.").length >= 3) return "";
        return s == null ? "" : s.trim();
    }

    public String getFalVideoModel() {
        return db.getSetting("fal_video_model", "fal-ai/wan/v2.2-a14b/text-to-video");
    }

    public String getReplicateKey() {
        String s = db.getSecret("plat:replicate");
        if (s.isEmpty()) s = db.getSetting("replicate_api_key", "");
        if (s.isEmpty()) {
            String mc = db.getSecret("mcp_token:replicate");
            if (mc.startsWith("r8_")) s = mc;
        }
        return s == null ? "" : s.trim();
    }

    public String getReplicateVideoModel() {
        return db.getSetting("replicate_video_model", "wan-video/wan-2.2-t2v-fast");
    }

    public String getPollinationsKey() {
        String s = db.getSecret("plat:pollinations");
        return s.isEmpty() ? db.getSetting("pollinations_api_key", "") : s;
    }

    public String getPollinationsVideoModel() {
        return db.getSetting("pollinations_video_model", "alibaba/wan-2.2-fast");
    }

    public String getConnectedVideoMcpToken(String sid) {
        String t = db.getSecret("mcp_token:" + sid);
        return t.isEmpty() ? db.getSecret("plat:" + sid) : t;
    }

    public String getCustomVideoUrl() {
        return db.getSetting("custom_video_url", "");
    }

    public String getCustomVideoKey() {
        return db.getSecret("plat:custom_video");
    }

    public String getCustomVideoModel() {
        return db.getSetting("custom_video_model", "");
    }

    public String getNamedVideoKey(String pid) {
        if (pid == null || pid.isEmpty()) return "";
        String s = db.getSecret("plat:" + pid);
        if (s.isEmpty()) s = db.getSetting(pid + "_api_key", "");
        if (s.isEmpty()) s = db.getSecret("mcp_token:" + pid);
        return s == null ? "" : s.replaceAll("\\s+", "").trim();
    }

    public String getVideoModel(String settingKey, String defVal) {
        String m = db.getSetting(settingKey, defVal);
        return (m == null || m.trim().isEmpty()) ? defVal : m.trim();
    }

    public void addLog(String msg) {
        if (msg == null) return;
        android.util.Log.d("JarvisMedia", msg);
    }
}
