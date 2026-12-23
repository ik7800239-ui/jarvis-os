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
        return db.getSetting("tts_provider", "auto");
    }

    public String getElevenLabsKey() {
        return db.getSecret("plat:elevenlabs");
    }

    public String getElevenLabsVoiceId() {
        return db.getSetting("elevenlabs_voice_id", "21m00Tcm4TlvDq8ikWAM");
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
        return db.getSetting("jarvis_voice_name", "en-IN-Chirp3-HD-Charon");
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

    public String getHfVideoToken() {
        String k = db.getSecret("api_key:huggingface");
        return k.isEmpty() ? db.getSecret("plat:huggingface") : k;
    }

    public String getHfVideoModel() {
        return db.getSetting("hf_video_model", "ali-vilab/text-to-video-ms-1.7b");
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

    public void addLog(String msg) {
        if (msg == null) return;
        android.util.Log.d("JarvisMedia", msg);
    }
}
