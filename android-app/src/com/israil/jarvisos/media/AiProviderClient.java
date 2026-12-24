package com.israil.jarvisos.media;

import com.israil.jarvisos.AgentNativeEngine;
import com.israil.jarvisos.JarvisRuntimeHost;

/**
 * Bridges StoryScript AI generation to the multi-provider AgentNativeEngine cascade
 * (Antigravity, Gemini OAuth/API, Groq, OpenRouter, etc.).
 */
public class AiProviderClient {

    public static boolean hasAnyRemoteProvider(MediaPrefsAdapter prefs) {
        JarvisRuntimeHost host = JarvisRuntimeHost.getIfCreated();
        if (host != null && host.engine != null) {
            return host.engine.hasAnyConnectedAiProvider();
        }
        if (prefs == null) return false;
        return !prefs.getGeminiKeyPool().isEmpty()
                || !prefs.db.getSecret("api_key:groq").isEmpty()
                || !prefs.db.getSecret("api_key:openrouter").isEmpty()
                || !prefs.db.getSecret("oauth_token:google_oauth").isEmpty();
    }

    public static String generateTextSimple(MediaPrefsAdapter prefs, String prompt, int timeoutMs) {
        JarvisRuntimeHost host = JarvisRuntimeHost.getIfCreated();
        if (host != null && host.engine != null) {
            return host.engine.quickTextCompletion(prompt, timeoutMs);
        }
        return "";
    }

    public static String generateVisionOrText(MediaPrefsAdapter prefs, String prompt, java.util.List<byte[]> jpegFrames, int timeoutMs) {
        JarvisRuntimeHost host = JarvisRuntimeHost.getIfCreated();
        if (host != null && host.engine != null) {
            if (jpegFrames != null && !jpegFrames.isEmpty()) {
                String res = host.engine.quickVisionCompletion(prompt, jpegFrames, timeoutMs);
                if (res != null && !res.trim().isEmpty()) return res;
            }
            return host.engine.quickTextCompletion(prompt, timeoutMs);
        }
        return "";
    }
}
