package com.israil.jarvisos;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.util.Base64;
import android.webkit.CookieManager;

import com.israil.jarvisos.media.HttpJson;
import com.israil.jarvisos.media.JarvisMediaProvider;
import com.israil.jarvisos.media.MediaLinkAnalyzer;
import com.israil.jarvisos.media.MediaPrefsAdapter;
import com.israil.jarvisos.media.StoryScript;
import com.israil.jarvisos.media.VideoRenderer2D;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates Video Synthesis, Style-Cloning (from YouTube/Instagram/Web links or clips),
 * 1..100 Daily Batch Campaign Scheduling, GitHub Instagram Repo Automation (Instagram-CLI-python /
 * instagrapi / AutoSocial), and YouTube Resumable OAuth/Bridge Uploading.
 */
public class JarvisSocialEngine {
    public static final String INSTA_GITHUB_REPO = "https://github.com/geetxnshgoyal/Instagram-CLI-python";
    public static final String AUTOSOCIAL_REPO = "https://github.com/Katzca/AutoSocial";
    public static final String YT_UPLOADER_REPO = "https://github.com/ContentAutomation/YouTubeUploader";
    private static final AtomicBoolean SOCIAL_RUN_ACTIVE = new AtomicBoolean(false);

    public interface BatchProgress {
        void onStep(int done, int total, String message);
    }

    public static String datePlusDays(int offsetDays) {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_YEAR, offsetDays);
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(c.getTime());
    }

    public static String todayDateStr() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    public static String nowHmStr() {
        return new SimpleDateFormat("HH:mm", Locale.US).format(new Date());
    }

    public static String nowHmPlusMinutes(int addMin) {
        Calendar c = Calendar.getInstance();
        if (addMin > 0) c.add(Calendar.MINUTE, addMin);
        return new SimpleDateFormat("HH:mm", Locale.US).format(c.getTime());
    }

    private static boolean isPlatformAlreadyUploaded(String statusVal, String plat) {
        if (statusVal == null || statusVal.trim().isEmpty()) return false;
        String low = statusVal.trim().toLowerCase(Locale.US);
        if (low.startsWith("uploaded")) return true;
        if ("instagram".equals(plat)) {
            return low.contains("instagram.com/reel/") || low.contains("instagram.com/p/");
        }
        if ("facebook".equals(plat)) {
            return low.contains("facebook.com/") || low.contains("fb.watch/");
        }
        return low.contains("youtu.be/") || low.contains("youtube.com/shorts/") || low.contains("youtube.com/watch?v=");
    }

    public static boolean isNetworkAvailable(Context ctx) {
        if (ctx == null) return true;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                Network nw = cm.getActiveNetwork();
                if (nw == null) return false;
                NetworkCapabilities nc = cm.getNetworkCapabilities(nw);
                return nc != null && (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                        || nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                        || nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN));
            }
            android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Exception ignored) {
            return true;
        }
    }

    public static boolean isNetworkOrTransientFailure(String err) {
        if (err == null || err.trim().isEmpty()) return false;
        String low = err.toLowerCase(Locale.US);
        if (low.contains("invalid") && (low.contains("password") || low.contains("credentials") || low.contains("token"))) {
            return false;
        }
        if (low.contains("not logged in") || low.contains("sign in") || low.contains("2fa") || low.contains("http 401") || low.contains("http 403")) {
            return false;
        }
        return low.contains("offline") || low.contains("network") || low.contains("unknownhost")
                || low.contains("unable to resolve") || low.contains("failed to connect")
                || low.contains("connect") || low.contains("timeout") || low.contains("timed out")
                || low.contains("unreachable") || low.contains("eai_again")
                || low.contains("connection reset") || low.contains("broken pipe")
                || low.contains("bridge offline") || low.contains("http 502")
                || low.contains("http 503") || low.contains("http 504") || low.contains("http 429");
    }

    public static JSONArray getUploadProvidersJson(Context ctx, JarvisDbHelper db) {
        JSONArray arr = new JSONArray();
        if (db == null) return arr;
        try {
            // 1. YouTube (Google OAuth + Browser Studio Cookie)
            String gTok = db.getSecret("oauth_token:google_oauth");
            String gSc = db.getSecret("oauth_scopes:google_oauth");
            boolean ytOauth = !gTok.isEmpty() && (gSc.isEmpty() || gSc.contains("youtube.upload"));
            boolean ytBrowser = GeckoBrowserEngine.hasCookieInVault(db, "youtube.com", "SID")
                    || GeckoBrowserEngine.hasCookieInVault(db, "youtube.com", "__Secure-3PAPISID");
            arr.put(new JSONObject()
                    .put("id", "youtube")
                    .put("name", "YouTube Shorts & Videos")
                    .put("oauth_connected", ytOauth)
                    .put("browser_connected", ytBrowser)
                    .put("connected", ytOauth || ytBrowser)
                    .put("auth_mode", ytOauth ? "Google OAuth + Browser" : (ytBrowser ? "Browser Cookies" : "Sign In Needed"))
                    .put("browser_url", "https://studio.youtube.com/"));

            // 2. Instagram (ID/Pass Instagrapi + Browser sessionid)
            boolean igPass = (!db.getSecret("ig_username").isEmpty() && !db.getSecret("ig_password").isEmpty())
                    || "1".equals(db.getSetting("ig_connected", "0"));
            boolean igSess = !db.getSecret("ig_sessionid").isEmpty()
                    || GeckoBrowserEngine.hasCookieInVault(db, "instagram.com", "sessionid");
            arr.put(new JSONObject()
                    .put("id", "instagram")
                    .put("name", "Instagram Reels")
                    .put("oauth_connected", igPass)
                    .put("browser_connected", igSess)
                    .put("connected", igPass || igSess)
                    .put("username", db.getSetting("ig_username_display", ""))
                    .put("auth_mode", igPass && igSess ? "ID/Pass + Browser" : (igPass ? "ID/Pass + Repo" : (igSess ? "Browser Cookies" : "Sign In Needed")))
                    .put("browser_url", "https://www.instagram.com/"));

            // 3. Facebook (Meta MCP/Graph Auth + Browser c_user Cookie)
            String fbTok = db.getSecret("mcp_token:facebook_pages_mcp");
            if (fbTok.isEmpty()) fbTok = db.getSecret("mcp_token:meta_mcp_server");
            if (fbTok.isEmpty()) fbTok = db.getSecret("mcp_token:meta_official");
            if (fbTok.isEmpty()) fbTok = db.getSecret("mcp_token:composio_rube");
            if (fbTok.isEmpty()) fbTok = db.getSecret("plat:facebook");
            boolean fbOauth = !fbTok.isEmpty();
            boolean fbBrowser = GeckoBrowserEngine.hasCookieInVault(db, "facebook.com", "c_user")
                    || GeckoBrowserEngine.hasCookieInVault(db, "facebook.com", "xs");
            arr.put(new JSONObject()
                    .put("id", "facebook")
                    .put("name", "Facebook Reels & Pages")
                    .put("oauth_connected", fbOauth)
                    .put("browser_connected", fbBrowser)
                    .put("connected", fbOauth || fbBrowser)
                    .put("auth_mode", fbOauth ? "Meta Auth + Browser" : (fbBrowser ? "Browser Cookies" : "Sign In Needed"))
                    .put("browser_url", "https://www.facebook.com/"));

            // 4. Google Flow (Video Generator — Browser Sign-In / Profiles)
            boolean flowBrowser = GeckoBrowserEngine.hasCookieInVault(db, "labs.google", "");
            arr.put(new JSONObject()
                    .put("id", "google_flow")
                    .put("name", "Google Flow (Video Engine)")
                    .put("oauth_connected", !db.getSecret("api_key:gemini").isEmpty())
                    .put("browser_connected", flowBrowser)
                    .put("connected", flowBrowser || !db.getSecret("api_key:gemini").isEmpty())
                    .put("auth_mode", flowBrowser ? "Browser Profile Ready" : "Sign In at labs.google")
                    .put("browser_url", "https://labs.google/fx/tools/flow"));

            // 5. Connected Social MCP Providers (Ootto, Composio, Meta, IG MCP, etc.)
            for (String[] sm : new String[][]{
                    {"ootto", "Ootto Social MCP", "https://mcp.ootto.ai/mcp"},
                    {"composio_rube", "Composio / Rube Social MCP", "https://composio.dev/"},
                    {"meta_mcp_server", "Meta Ecosystem MCP", "https://github.com/oliverames/meta-mcp-server"},
                    {"facebook_pages_mcp", "Facebook Pages MCP", "https://github.com/HagaiHen/facebook-mcp-server"}
            }) {
                String tok = db.getSecret("mcp_token:" + sm[0]);
                boolean mc = !tok.isEmpty();
                if (mc) {
                    arr.put(new JSONObject()
                            .put("id", sm[0])
                            .put("name", sm[1])
                            .put("oauth_connected", true)
                            .put("browser_connected", false)
                            .put("connected", true)
                            .put("auth_mode", "MCP OAuth / Token")
                            .put("browser_url", sm[2]));
                }
            }
        } catch (Exception ignored) {}
        return arr;
    }

    public static JSONObject installInstaRepo(Context ctx, JarvisDbHelper db, AgentNativeEngine engine) {
        try {
            String setupCmd = "python3 -m pip install --quiet instagrapi pillow requests 2>/dev/null || "
                    + "pip install --quiet instagrapi pillow requests 2>/dev/null || true";
            JSONObject gitRes = engine.installGitRepoTool(
                    INSTA_GITHUB_REPO,
                    "Instagram-CLI-python",
                    "Automates Instagram Reels, Posts, Stories and DM/Session login without Meta Dev API.",
                    setupCmd
            );
            db.setSetting("insta_repo_installed", gitRes.optBoolean("ok", false) ? "1" : "0");
            db.setSetting("insta_repo_dir", gitRes.optString("install_dir", "~/.jarvis-tools/Instagram-CLI-python"));
            return gitRes;
        } catch (Exception e) {
            try {
                return new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
                return new JSONObject();
            }
        }
    }

    public static JSONObject saveAndVerifyIgAuth(JarvisDbHelper db, AgentNativeEngine engine,
                                                 String username, String password, String sessionId) {
        return saveAndVerifyIgAuth(db, engine, username, password, sessionId, "");
    }

    public static JSONObject saveAndVerifyIgAuth(JarvisDbHelper db, AgentNativeEngine engine,
                                                 String username, String password, String sessionId, String verificationCode) {
        JSONObject out = new JSONObject();
        try {
            String u = username == null ? "" : username.trim().replaceAll("^@+", "");
            String p = password == null ? "" : password.trim();
            String s = sessionId == null ? "" : sessionId.trim();
            String vc = verificationCode == null ? "" : verificationCode.trim();
            if (!u.isEmpty()) {
                db.setSecret("ig_username", u);
                db.setSetting("ig_username_display", u);
            }
            if (!p.isEmpty()) db.setSecret("ig_password", p);
            if (!s.isEmpty()) db.setSecret("ig_sessionid", s);

            String bridge = engine.getActiveBridgeBaseUrlForWork();
            if (!bridge.isEmpty()) {
                JSONObject body = new JSONObject()
                        .put("username", !u.isEmpty() ? u : db.getSecret("ig_username"))
                        .put("password", !p.isEmpty() ? p : db.getSecret("ig_password"))
                        .put("sessionid", !s.isEmpty() ? s : db.getSecret("ig_sessionid"))
                        .put("verification_code", vc);
                JSONObject br = engine.bridgePostAt(bridge, "/api/social/login_ig", body, 90000);
                if (br != null && br.length() > 0) {
                    if (br.optBoolean("ok", false)) {
                        db.setSetting("ig_connected", "1");
                    }
                    return br;
                }
            }
            boolean hasCreds = !db.getSecret("ig_sessionid").isEmpty()
                    || (!db.getSecret("ig_username").isEmpty() && !db.getSecret("ig_password").isEmpty());
            db.setSetting("ig_connected", hasCreds ? "1" : "0");
            return out.put("ok", hasCreds)
                    .put("username", db.getSetting("ig_username_display", ""))
                    .put("has_sessionid", !db.getSecret("ig_sessionid").isEmpty())
                    .put("message", bridge.isEmpty()
                            ? "Instagram credentials saved in Vault. Connect Termux/Linux Bridge to verify live @username login."
                            : "Instagram credentials saved cleanly.");
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    public static void applyVoiceAndVideoOverrides(JarvisDbHelper db, String voicePersona, String videoEngine, String topicPrompt) {
        if (db == null) return;
        String vp = (voicePersona == null ? "" : voicePersona).trim().toLowerCase(Locale.US);
        String ve = (videoEngine == null ? "" : videoEngine).trim().toLowerCase(Locale.US);
        String combined = (vp + " " + (topicPrompt == null ? "" : topicPrompt)).toLowerCase(Locale.US);

        if (vp.contains("bunty") || vp.equals("7b9myhmnp0y2qsh1fnbl") || combined.contains("bunty")) {
            db.setSetting("elevenlabs_voice_id", "7b9mYhmnp0y2qSH1FnBL");
            db.setSetting("jarvis_voice_name", "hi-IN-MadhurNeural");
            db.setSetting("tts_provider", "auto_neural");
        } else if (vp.contains("viraj") || vp.equals("k24ec7jpugk8zmtqyrpv") || combined.contains("viraj")) {
            db.setSetting("elevenlabs_voice_id", "K24eC7JpUgk8zMtQYrpV");
            db.setSetting("jarvis_voice_name", "hi-IN-MadhurNeural");
            db.setSetting("tts_provider", "auto_neural");
        } else if (vp.contains("laksh") || vp.equals("nwuvedgfwpyogo4zlbhp") || combined.contains("laksh")) {
            db.setSetting("elevenlabs_voice_id", "nwuvEDGFwpyogO4zlBHp");
            db.setSetting("jarvis_voice_name", "hi-IN-MadhurNeural");
            db.setSetting("tts_provider", "auto_neural");
        } else if (vp.contains("kokoro_alpha") || combined.contains("kokoro female")) {
            db.setSetting("tts_provider", "sherpa_kokoro_alpha");
        } else if (vp.contains("kokoro") || combined.contains("kokoro")) {
            db.setSetting("tts_provider", "sherpa_kokoro_omega");
        } else if (vp.contains("priyamvada") || combined.contains("priyamvada")) {
            db.setSetting("tts_provider", "sherpa_piper_priyamvada");
        } else if (vp.contains("pratham") || combined.contains("pratham")) {
            db.setSetting("tts_provider", "sherpa_piper_pratham");
        } else if (vp.contains("rohan") || vp.contains("piper") || vp.contains("sherpa") || combined.contains("piper")) {
            db.setSetting("tts_provider", "sherpa_piper_rohan");
        } else if (vp.contains("swara") || combined.contains("female voice")) {
            db.setSetting("jarvis_voice_name", "hi-IN-SwaraNeural");
            db.setSetting("tts_provider", "auto_neural");
        }

        if (ve.contains("remotion_three") || ve.contains("remotion-three") || ve.contains("@remotion/three")
                || ve.contains("three") || ve.contains("zach") || ve.contains("low-poly")) {
            db.setSetting("video_provider", "threejs_3d");
        } else if (ve.contains("html")) {
            db.setSetting("video_provider", "html_motion");
        } else if (ve.contains("shotcraft") || ve.contains("auto2d") || ve.contains("auto3d")) {
            db.setSetting("video_provider", "auto2d_pro");
        } else if (ve.contains("pollinations")) {
            db.setSetting("video_provider", "pollinations_motion");
        } else if (!ve.isEmpty()) {
            db.setSetting("video_provider", ve);
        } else if (com.israil.jarvisos.media.VideoProviderEngine.hasExplicitAiVideoKeyword(combined)) {
            String cur = db.getSetting("video_provider", "html_motion");
            if (cur == null || cur.trim().isEmpty() || "html_motion".equals(cur)) {
                db.setSetting("video_provider", "auto_cascade");
            }
        } else {
            db.setSetting("video_provider", "html_motion");
        }
    }

    public static JSONObject renderSingleStyledVideo(Context ctx, JarvisDbHelper db,
                                                     String topicPrompt, String referenceUrl,
                                                     int aspect, int durationSec) throws Exception {
        return renderSingleStyledVideo(ctx, db, null, topicPrompt, referenceUrl, aspect, durationSec);
    }

    public static JSONObject renderSingleStyledVideo(Context ctx, JarvisDbHelper db, AgentNativeEngine engine,
                                                     String topicPrompt, String referenceUrl,
                                                     int aspect, int durationSec) throws Exception {
        return renderSingleStyledVideo(ctx, db, engine, topicPrompt, referenceUrl, aspect, durationSec, "", "");
    }

    public static JSONObject renderSingleStyledVideo(Context ctx, JarvisDbHelper db, AgentNativeEngine engine,
                                                     String topicPrompt, String referenceUrl,
                                                     int aspect, int durationSec,
                                                     String customScenesJson, String customHtml) throws Exception {
        return renderSingleStyledVideo(ctx, db, engine, topicPrompt, referenceUrl, aspect, durationSec, customScenesJson, customHtml, true);
    }

    public static JSONObject renderSingleStyledVideo(Context ctx, JarvisDbHelper db, AgentNativeEngine engine,
                                                     String topicPrompt, String referenceUrl,
                                                     int aspect, int durationSec,
                                                     String customScenesJson, String customHtml,
                                                     boolean saveToStudio) throws Exception {
        MediaPrefsAdapter prefs = new MediaPrefsAdapter(db);
        if (aspect == 0 || aspect == 1) prefs.setAspect(aspect);
        if (durationSec >= 8) prefs.setDurationSec(durationSec);

        MediaLinkAnalyzer.PendingAttachment clip = MediaLinkAnalyzer.consumePendingAttachment();
        String localVidPath = (clip != null && "video".equals(clip.kind) && clip.localPath != null && !clip.localPath.isEmpty())
                ? clip.localPath : MediaLinkAnalyzer.getLastAttachedVideoPath();
        java.util.List<byte[]> extraFrames = (clip != null && clip.frames != null && !clip.frames.isEmpty())
                ? clip.frames : MediaLinkAnalyzer.getLastAttachedFrames();

        StoryScript script = null;
        if (customScenesJson != null && customScenesJson.trim().startsWith("[")) {
            try {
                JSONArray arr = new JSONArray(customScenesJson);
                if (arr.length() >= 2) {
                    JSONObject wrapper = new JSONObject()
                            .put("title", topicPrompt != null && !topicPrompt.isEmpty() ? topicPrompt : "JarvisOS Motion")
                            .put("scenes", arr);
                    script = StoryScript.parseJson(wrapper.toString(), prefs);
                    if (script != null) {
                        script.durationSec = prefs.getDurationSec();
                        script.aspectMode = prefs.getAspect();
                    }
                }
            } catch (Exception ignored) {}
        }
        com.israil.jarvisos.media.VideoStyleCloner.CloneResult cloned = null;
        if (script == null) {
            cloned = com.israil.jarvisos.media.VideoStyleCloner.cloneAndBuildScript(
                    ctx, prefs, engine, topicPrompt, referenceUrl, localVidPath, extraFrames);
            script = cloned.script;
        }
        if (customHtml != null && customHtml.trim().length() > 160 && customHtml.contains("__seekTo")) {
            script.customHtml = customHtml;
        }
        VideoRenderer2D.RenderResult rr = VideoRenderer2D.render(ctx, prefs, script, null);
        Uri contentVideoUri = JarvisMediaProvider.uriForVaultFile(rr.mp4File.getName());
        Uri contentThumbUri = JarvisMediaProvider.uriForVaultFile(rr.thumbFile.getName());

        JSONObject res = new JSONObject()
                .put("ok", true)
                .put("kind", "video")
                .put("title", script.title)
                .put("caption", script.fullCaption())
                .put("topic", topicPrompt == null ? script.title : topicPrompt)
                .put("source_ref", referenceUrl == null ? "" : referenceUrl.trim())
                .put("aspect", script.aspectMode)
                .put("style_archetype", (cloned != null && cloned.blueprint != null) ? cloned.blueprint.styleArchetype : "motion_graphics")
                .put("caption_style", (cloned != null && cloned.blueprint != null) ? cloned.blueprint.captionStyle : "center_pop")
                .put("motion_style", (cloned != null && cloned.blueprint != null) ? cloned.blueprint.motionStyle : "fast_cut")
                .put("duration_sec", Math.round(rr.durationSec))
                .put("video_path", rr.mp4File.getAbsolutePath())
                .put("video_uri", contentVideoUri.toString())
                .put("thumb_path", rr.thumbFile.getAbsolutePath())
                .put("thumb_uri", contentThumbUri.toString())
                .put("three_html_path", rr.threeHtmlFile != null ? rr.threeHtmlFile.getAbsolutePath() : "")
                .put("gallery_uri", rr.mediaStoreUri != null ? rr.mediaStoreUri.toString() : "");
        if (saveToStudio && db != null) {
            JSONObject stPost = db.upsertSingleVideoToStudio(res);
            if (stPost != null) res.put("studio_id", stPost.optString("id", ""));
        }
        return res;
    }

    public static JSONObject generateAndScheduleBatch(Context ctx, JarvisDbHelper db, AgentNativeEngine engine,
                                                      String topicPrompt, String referenceUrl,
                                                      int rawCount, String dailyTime, String platforms,
                                                      int aspect, int durationSec, boolean renderNowFirstTwo,
                                                      BatchProgress cb) throws Exception {
        int count = Math.max(1, Math.min(100, rawCount));
        String dTime = (dailyTime == null || !dailyTime.matches("\\d{1,2}:\\d{2}")) ? "19:00" : dailyTime;
        String plats = (platforms == null || platforms.trim().isEmpty()) ? "instagram,youtube" : platforms.trim();
        String baseTopic = (topicPrompt == null || topicPrompt.trim().isEmpty()) ? "Daily Viral Tech & AI Growth" : topicPrompt.trim();

        String refSummary = "";
        if (referenceUrl != null && !referenceUrl.trim().isEmpty() && referenceUrl.trim().startsWith("http")) {
            if (cb != null) cb.onStep(0, count, "Analyzing reference video/link style...");
            JSONObject refInfo = MediaLinkAnalyzer.analyzeUrlSmart(referenceUrl.trim(), 12000);
            if (refInfo.optBoolean("success", false)) {
                refSummary = refInfo.optString("summary", "");
                if (refSummary.length() > 1400) refSummary = refSummary.substring(0, 1400);
            }
        }

        // Ask connected AI once for N varied subtopics/titles so Day 1..N stay unique!
        JSONArray variations = new JSONArray();
        if (engine != null && engine.hasAnyConnectedAiProvider()) {
            try {
                if (cb != null) cb.onStep(0, count, "Planning " + count + " unique daily episode scripts...");
                String planPrompt = "Create " + count + " distinct, high-retention daily Reel/Shorts video titles & short punchy angles based on:\n"
                        + "Topic: " + baseTopic + "\n"
                        + (refSummary.isEmpty() ? "" : ("Reference style:\n" + refSummary + "\n"))
                        + "Return STRICT JSON array of " + count + " concise title strings, no markdown.";
                String raw = engine.quickTextCompletion(planPrompt, 24000);
                if (raw != null && !raw.isEmpty()) {
                    String cln = raw.replace("```json", "").replace("```", "").trim();
                    int a = cln.indexOf('[');
                    int b = cln.lastIndexOf(']');
                    if (a >= 0 && b > a) {
                        variations = new JSONArray(cln.substring(a, b + 1));
                    }
                }
            } catch (Exception ignored) {}
        }

        String batchId = "b_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        JSONArray batchRows = new JSONArray();
        JSONArray renderedSamples = new JSONArray();
        int immediateRenderCount = renderNowFirstTwo ? Math.min(count, 2) : 0;

        for (int i = 0; i < count; i++) {
            String dayDate = datePlusDays(i);
            String varAngle = (i < variations.length() && !variations.optString(i, "").trim().isEmpty())
                    ? variations.optString(i).trim()
                    : (baseTopic + " — Part #" + (i + 1) + " (" + getAngleTag(i) + ")");
            String title = varAngle.length() > 88 ? varAngle.substring(0, 88) : varAngle;
            String videoPath = "";
            String videoUri = "";
            String thumbUri = "";
            String caption = title + "\n\nDay #" + (i + 1) + "/" + count + " automated by JarvisOS\n#JarvisOS #AI #Reels #Shorts";
            String status = "PENDING";

            if (i < immediateRenderCount) {
                if (cb != null) cb.onStep(i + 1, count, "Rendering Day #" + (i + 1) + " HD MP4...");
                try {
                    JSONObject rr = renderSingleStyledVideo(ctx, db, engine, varAngle + (refSummary.isEmpty() ? "" : ("\nStyle: " + refSummary)), referenceUrl, aspect, durationSec, "", "", false);
                    if (rr.optBoolean("ok", false)) {
                        videoPath = rr.optString("video_path", "");
                        videoUri = rr.optString("video_uri", "");
                        thumbUri = rr.optString("thumb_uri", "");
                        if (!rr.optString("caption", "").isEmpty()) caption = rr.optString("caption");
                        status = "RENDERED";
                        renderedSamples.put(rr);
                    }
                } catch (Exception ignored) {}
            }

            batchRows.put(new JSONObject()
                    .put("id", "sp_" + batchId + "_" + String.format(Locale.US, "%03d", i + 1))
                    .put("batch_id", batchId)
                    .put("scheduled_date", dayDate)
                    .put("schedule_time", dTime)
                    .put("platforms", plats)
                    .put("title", title)
                    .put("caption", caption)
                    .put("topic", varAngle)
                    .put("source_ref", referenceUrl == null ? "" : referenceUrl.trim())
                    .put("aspect", aspect)
                    .put("duration_sec", durationSec)
                    .put("video_path", videoPath)
                    .put("video_uri", videoUri)
                    .put("thumb_uri", thumbUri)
                    .put("status", status));
        }

        JSONArray saved = db.enqueueSocialBatch(batchRows);
        db.setSetting("social_schedule_time", dTime);
        db.setSetting("social_default_platforms", plats);
        db.setSetting("social_schedule_enabled", "1");
        JarvisDailyReceiver.rescheduleDailyAlarm(ctx, db);

        return new JSONObject()
                .put("ok", true)
                .put("batch_id", batchId)
                .put("scheduled_count", saved.length())
                .put("first_date", datePlusDays(0))
                .put("last_date", datePlusDays(count - 1))
                .put("daily_time", dTime)
                .put("platforms", plats)
                .put("rendered_samples", renderedSamples)
                .put("stats", db.getSocialStatsJson());
    }

    private static String getAngleTag(int idx) {
        String[] angles = {"Hook Secret", "Pro Workflow", "Before vs After", "Speed Hack", "Common Mistake", "Step-by-Step", "Real Result", "Tool Breakdown"};
        return angles[idx % angles.length];
    }

    public static JSONObject runPostNow(Context ctx, JarvisDbHelper db, AgentNativeEngine engine, String postId) throws Exception {
        return runPostNow(ctx, db, engine, postId, true);
    }

    public static JSONObject runPostNow(Context ctx, JarvisDbHelper db, AgentNativeEngine engine, String postId, boolean allowRetryFailed) throws Exception {
        if (!db.claimSocialPost(postId, allowRetryFailed)) {
            JSONObject cur = db.getSocialPost(postId);
            if (cur == null) return new JSONObject().put("ok", false).put("error", "Post not found: " + postId);
            return new JSONObject()
                    .put("ok", false)
                    .put("skipped", true)
                    .put("id", postId)
                    .put("status", cur.optString("status", ""))
                    .put("message", "Post already uploaded or upload currently running (duplicate blocked).");
        }
        JSONObject post = db.getSocialPost(postId);
        if (post == null) return new JSONObject().put("ok", false).put("error", "Post not found: " + postId);

        String vPath = post.optString("video_path", "");
        String vUri = post.optString("video_uri", "");
        String thumbUri = post.optString("thumb_uri", "");
        String title = post.optString("title", "JarvisOS Short");
        String caption = post.optString("caption", title + "\n#JarvisOS #Shorts #Reels");
        String prevIg = post.optString("ig_status", "");
        String prevYt = post.optString("yt_status", "");
        String prevFb = post.optString("fb_status", "");
        int retryCount = post.optInt("retry_count", 0);

        try {
            if (vPath.isEmpty() || !new File(vPath).isFile()) {
                JSONObject rr = renderSingleStyledVideo(ctx, db, engine,
                        post.optString("topic", title),
                        post.optString("source_ref", ""),
                        post.optInt("aspect", 0),
                        post.optInt("duration_sec", 16), "", "", false);
                vPath = rr.optString("video_path", "");
                vUri = rr.optString("video_uri", "");
                thumbUri = rr.optString("thumb_uri", "");
                if (!rr.optString("caption", "").isEmpty() && caption.trim().isEmpty()) caption = rr.optString("caption");
                ContentValues cvRender = new ContentValues();
                cvRender.put("video_path", vPath);
                cvRender.put("video_uri", vUri);
                cvRender.put("thumb_uri", thumbUri);
                cvRender.put("caption", caption);
                db.updateSocialPost(postId, cvRender);
            }

            File mp4 = new File(vPath);
            if (!mp4.isFile()) {
                ContentValues cvFail = new ContentValues();
                cvFail.put("status", "FAILED");
                cvFail.put("last_error", "Video render file missing");
                cvFail.put("ig_status", "Video render missing");
                cvFail.put("yt_status", "Video render missing");
                db.updateSocialPost(postId, cvFail);
                return new JSONObject().put("ok", false).put("error", "Video render missing");
            }

            if (!isNetworkAvailable(ctx)) {
                ContentValues cvWait = new ContentValues();
                cvWait.put("status", "WAITING_NET");
                cvWait.put("last_error", "Internet offline — queued to auto-upload as soon as net reconnects");
                cvWait.put("retry_count", retryCount + 1);
                db.updateSocialPost(postId, cvWait);
                JarvisDailyReceiver.scheduleWaitingNetUploadJob(ctx);
                return new JSONObject()
                        .put("ok", false)
                        .put("waiting_net", true)
                        .put("id", postId)
                        .put("status", "WAITING_NET")
                        .put("message", "Internet offline — Waiting Net queued (will auto-upload when online).");
            }

            String plats = post.optString("platforms", "instagram,youtube").toLowerCase(Locale.US);
            boolean needIg = plats.contains("instagram") || plats.contains("ig");
            boolean needYt = plats.contains("youtube") || plats.contains("yt");
            boolean needFb = plats.contains("facebook") || plats.contains("fb") || plats.contains("meta");
            if (!needIg && !needYt && !needFb) needYt = true;

            String igRes = needIg ? "skipped" : "not_requested";
            String ytRes = needYt ? "skipped" : "not_requested";
            String fbRes = needFb ? "skipped" : "not_requested";
            boolean igOk = !needIg;
            boolean ytOk = !needYt;
            boolean fbOk = !needFb;
            boolean sawTransientNetErr = false;
            String lastErrMsg = "";

            if (needIg) {
                if (isPlatformAlreadyUploaded(prevIg, "instagram")) {
                    igRes = prevIg;
                    igOk = true;
                } else {
                    JSONObject rIg = uploadToInstagramViaBridgeOrApp(ctx, db, engine, mp4, caption);
                    String msg = rIg.optString("message", rIg.optString("error", "done"));
                    igOk = rIg.optBoolean("ok", false);
                    igRes = igOk ? ("UPLOADED: " + msg) : msg;
                    if (!igOk) {
                        if (isNetworkOrTransientFailure(msg)) sawTransientNetErr = true;
                        lastErrMsg = msg;
                    }
                }
            }
            if (needYt) {
                if (isPlatformAlreadyUploaded(prevYt, "youtube")) {
                    ytRes = prevYt;
                    ytOk = true;
                } else {
                    JSONObject rYt = uploadToYouTube(db, engine, mp4, title, caption);
                    String msg = rYt.optString("message", rYt.optString("error", "done"));
                    ytOk = rYt.optBoolean("ok", false);
                    ytRes = ytOk ? ("UPLOADED: " + msg) : msg;
                    if (!ytOk) {
                        if (isNetworkOrTransientFailure(msg)) sawTransientNetErr = true;
                        lastErrMsg = msg;
                    }
                }
            }
            if (needFb) {
                if (isPlatformAlreadyUploaded(prevFb, "facebook")) {
                    fbRes = prevFb;
                    fbOk = true;
                } else {
                    JSONObject rFb = uploadToFacebook(db, engine, mp4, caption);
                    String msg = rFb.optString("message", rFb.optString("error", "done"));
                    fbOk = rFb.optBoolean("ok", false);
                    fbRes = fbOk ? ("UPLOADED: " + msg) : msg;
                    if (!fbOk) {
                        if (isNetworkOrTransientFailure(msg)) sawTransientNetErr = true;
                        lastErrMsg = msg;
                    }
                }
            }

            boolean allOk = igOk && ytOk && fbOk;
            String finalStatus = allOk ? "UPLOADED" : ((sawTransientNetErr || !isNetworkAvailable(ctx)) ? "WAITING_NET" : "FAILED");
            ContentValues cv = new ContentValues();
            cv.put("status", finalStatus);
            cv.put("ig_status", igRes);
            cv.put("yt_status", ytRes);
            cv.put("fb_status", fbRes);
            cv.put("last_error", allOk ? "" : lastErrMsg);
            cv.put("retry_count", allOk ? 0 : (retryCount + 1));
            db.updateSocialPost(postId, cv);
            if ("WAITING_NET".equals(finalStatus)) {
                JarvisDailyReceiver.scheduleWaitingNetUploadJob(ctx);
            } else {
                JarvisDailyReceiver.scheduleWaitingNetUploadJobIfNeeded(ctx, db);
            }

            return new JSONObject()
                    .put("ok", allOk)
                    .put("waiting_net", "WAITING_NET".equals(finalStatus))
                    .put("id", postId)
                    .put("status", finalStatus)
                    .put("instagram", igRes)
                    .put("youtube", ytRes)
                    .put("facebook", fbRes)
                    .put("video_uri", vUri);
        } catch (Exception ex) {
            String errMsg = String.valueOf(ex.getMessage());
            boolean waitNet = !isNetworkAvailable(ctx) || isNetworkOrTransientFailure(errMsg);
            ContentValues cvErr = new ContentValues();
            cvErr.put("status", waitNet ? "WAITING_NET" : "FAILED");
            cvErr.put("last_error", errMsg);
            cvErr.put("retry_count", retryCount + 1);
            cvErr.put("ig_status", prevIg.isEmpty() ? errMsg : prevIg);
            cvErr.put("yt_status", prevYt.isEmpty() ? errMsg : prevYt);
            cvErr.put("fb_status", prevFb.isEmpty() ? errMsg : prevFb);
            db.updateSocialPost(postId, cvErr);
            if (waitNet) {
                JarvisDailyReceiver.scheduleWaitingNetUploadJob(ctx);
                return new JSONObject().put("ok", false).put("waiting_net", true).put("status", "WAITING_NET").put("error", errMsg);
            }
            throw ex;
        }
    }

    public static JSONObject runDueTodayPosts(Context ctx, JarvisDbHelper db, AgentNativeEngine engine) throws Exception {
        return runDueTodayPosts(ctx, db, engine, 2);
    }

    public static JSONObject runDueTodayPosts(Context ctx, JarvisDbHelper db, AgentNativeEngine engine, int graceMinutes) throws Exception {
        if (!SOCIAL_RUN_ACTIVE.compareAndSet(false, true)) {
            return new JSONObject().put("ok", true).put("skipped", true).put("processed", 0).put("message", "Scheduled upload run already in progress.");
        }
        try {
            String hmCheck = graceMinutes > 0 ? nowHmPlusMinutes(graceMinutes) : nowHmStr();
            JSONArray due = db.getDueSocialPosts(todayDateStr(), hmCheck);
            JSONArray results = new JSONArray();
            for (int i = 0; i < due.length(); i++) {
                String pid = due.getJSONObject(i).optString("id", "");
                if (!pid.isEmpty()) results.put(runPostNow(ctx, db, engine, pid, false));
            }
            if (due.length() > 0) db.setSetting("last_social_run_date", todayDateStr());
            return new JSONObject().put("ok", true).put("processed", results.length()).put("results", results);
        } finally {
            SOCIAL_RUN_ACTIVE.set(false);
        }
    }

    private static JSONObject uploadToInstagramViaBridgeOrApp(Context ctx, JarvisDbHelper db, AgentNativeEngine engine,
                                                             File mp4, String caption) {
        JSONObject out = new JSONObject();
        try {
            String igSess = db.getSecret("ig_sessionid");
            if (igSess.isEmpty()) {
                try {
                    String ck = CookieManager.getInstance().getCookie("https://www.instagram.com");
                    if (ck != null && ck.contains("sessionid=")) {
                        for (String part : ck.split(";")) {
                            String tr = part.trim();
                            if (tr.startsWith("sessionid=") && tr.length() > 14) {
                                igSess = tr.substring("sessionid=".length()).trim();
                                db.setSecret("ig_sessionid", igSess);
                                db.setSetting("ig_connected", "1");
                                break;
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }
            String bridge = engine != null ? engine.getActiveBridgeBaseUrlForWork() : "";
            if (bridge.isEmpty() && engine != null) {
                try {
                    engine.trySilentWakeTermuxBridge();
                    for (int w = 0; w < 12; w++) {
                        Thread.sleep(500);
                        bridge = engine.getActiveBridgeBaseUrlForWork();
                        if (!bridge.isEmpty()) break;
                    }
                } catch (Exception ignored) {}
            }
            if (!bridge.isEmpty()) {
                // Stage raw MP4 bytes onto the Bridge so Termux/Linux Python Instagram-CLI-python (instagrapi) has direct local file access!
                String remotePath = stageVideoToBridge(bridge, mp4);
                if (!remotePath.isEmpty()) {
                    JSONObject body = new JSONObject()
                            .put("video_path", remotePath)
                            .put("caption", caption)
                            .put("username", db.getSecret("ig_username"))
                            .put("password", db.getSecret("ig_password"))
                            .put("sessionid", igSess)
                            .put("repo_dir", db.getSetting("insta_repo_dir", "~/.jarvis-tools/Instagram-CLI-python"));
                    JSONObject res = engine.bridgePostAt(bridge, "/api/social/upload_ig", body, 120000);
                    if (res != null && res.optBoolean("ok", false)) return res;
                    if (res != null && res.length() > 0 && !GeckoBrowserEngine.hasCookieInVault(db, "instagram.com", "sessionid")) {
                        return res;
                    }
                }
            }
            if (GeckoBrowserEngine.hasCookieInVault(db, "instagram.com", "sessionid")) {
                JSONObject browRes = uploadViaGeckoBrowser(db, "instagram", mp4, "", caption);
                if (browRes.optBoolean("ok", false)) return browRes;
                if (!browRes.optString("error", "").isEmpty() && !(ctx instanceof android.app.Activity)) {
                    return browRes;
                }
            }
            // Only open interactive Share Intent when triggered while Activity is in foreground (Android 10+ blocks BAL from closed app)
            if ((ctx instanceof android.app.Activity) && isAppInstalled(ctx, "com.instagram.android")) {
                Uri uri = JarvisMediaProvider.uriForVaultFile(mp4.getName());
                Intent sh = new Intent(Intent.ACTION_SEND);
                sh.setPackage("com.instagram.android");
                sh.setType("video/*");
                sh.putExtra(Intent.EXTRA_STREAM, uri);
                sh.putExtra(Intent.EXTRA_TEXT, caption);
                sh.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                ctx.startActivity(sh);
                return out.put("ok", true).put("message", "Opened Instagram Reels share sheet (connect Termux Bridge for headless GitHub Instagram-CLI-python upload).");
            }
            return out.put("ok", false).put("error", "Termux/Linux Bridge offline for closed-app IG auto-post (run `jarvis-os serve` in Termux or enable Bridge wake).");
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    private static JSONObject uploadToYouTube(JarvisDbHelper db, AgentNativeEngine engine, File mp4, String title, String caption) {
        JSONObject out = new JSONObject();
        try {
            String token = db.getSecret("oauth_token:google_oauth");
            String grantedScopes = db.getSecret("oauth_scopes:google_oauth");
            if (!token.isEmpty() && !grantedScopes.isEmpty() && !grantedScopes.contains("youtube.upload")) {
                token = "";
            }
            if (token.isEmpty()) token = db.getSecret("oauth_token:yt_oauth");
            String refreshTok = db.getSecret("oauth_refresh:google_oauth");
            if (token.isEmpty() && !refreshTok.isEmpty() && engine != null && (grantedScopes.isEmpty() || grantedScopes.contains("youtube.upload"))) {
                token = engine.refreshGoogleOAuthAccessToken("google_oauth");
            }
            if (!token.isEmpty()) {
                JSONObject meta = new JSONObject()
                        .put("snippet", new JSONObject()
                                .put("title", title.length() > 95 ? title.substring(0, 95) : title)
                                .put("description", caption)
                                .put("tags", new JSONArray().put("JarvisOS").put("Shorts").put("AI"))
                                .put("categoryId", "22"))
                        .put("status", new JSONObject()
                                .put("privacyStatus", db.getSetting("yt_privacy", "public"))
                                .put("selfDeclaredMadeForKids", false));
                Map<String, String> hdr = new HashMap<>();
                hdr.put("Authorization", "Bearer " + token);
                hdr.put("X-Upload-Content-Length", String.valueOf(mp4.length()));
                hdr.put("X-Upload-Content-Type", "video/mp4");
                String initUrl = "https://www.googleapis.com/upload/youtube/v3/videos?uploadType=resumable&part=snippet,status";
                HttpJson.Resp init = HttpJson.postJson(initUrl, hdr, meta.toString(), 25000);
                if (!init.ok && init.code == 401 && engine != null) {
                    String rt = engine.refreshGoogleOAuthAccessToken("google_oauth");
                    if (!rt.isEmpty()) {
                        hdr.put("Authorization", "Bearer " + rt);
                        init = HttpJson.postJson(initUrl, hdr, meta.toString(), 25000);
                    }
                }
                if (init.ok && init.locationHeader != null && !init.locationHeader.isEmpty()) {
                    Map<String, String> putHdr = new HashMap<>();
                    putHdr.put("Authorization", "Bearer " + hdr.get("Authorization").replace("Bearer ", ""));
                    HttpJson.Resp up = HttpJson.streamFile("PUT", init.locationHeader, putHdr, "video/mp4", mp4, 180000);
                    if (up.ok) {
                        String vidId = new JSONObject(up.body).optString("id", "");
                        return out.put("ok", true).put("message", "Uploaded to YouTube: https://youtu.be/" + vidId);
                    }
                    return out.put("ok", false).put("error", "YouTube stream error: " + up.error);
                }
            }
            // Fallback to Bridge YouTube cookie / AutoSocial uploader if signed in via cookies.json
            String bridge = engine != null ? engine.getActiveBridgeBaseUrlForWork() : "";
            if (!bridge.isEmpty()) {
                String remotePath = stageVideoToBridge(bridge, mp4);
                if (!remotePath.isEmpty()) {
                    JSONObject body = new JSONObject()
                            .put("video_path", remotePath)
                            .put("title", title)
                            .put("description", caption);
                    JSONObject br = engine.bridgePostAt(bridge, "/api/social/upload_yt", body, 120000);
                    if (br != null && br.length() > 0) return br;
                }
            }
            if (GeckoBrowserEngine.hasCookieInVault(db, "youtube.com", "SID")
                    || GeckoBrowserEngine.hasCookieInVault(db, "youtube.com", "__Secure-3PAPISID")) {
                JSONObject ytBrow = uploadViaGeckoBrowser(db, "youtube", mp4, title, caption);
                if (ytBrow.optBoolean("ok", false)) return ytBrow;
                if (!ytBrow.optString("error", "").isEmpty()) return ytBrow;
            }
            return out.put("ok", false).put("error", "YouTube not signed in (use Google OAuth or YouTube Studio Browser Sign-In in Studio Upload Providers).");
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    private static JSONObject uploadToFacebook(JarvisDbHelper db, AgentNativeEngine engine, File mp4, String caption) {
        JSONObject out = new JSONObject();
        try {
            // 1. Facebook Graph API via Page Token / Connected Meta MCP Token if stored
            String pageId = db.getSetting("facebook_page_id", "").trim();
            String fbTok = db.getSecret("plat:facebook");
            if (fbTok.isEmpty()) fbTok = db.getSecret("mcp_token:facebook_pages_mcp");
            if (fbTok.isEmpty()) fbTok = db.getSecret("mcp_token:meta_mcp_server");
            if (fbTok.isEmpty()) fbTok = db.getSecret("mcp_token:meta_official");
            if (!fbTok.isEmpty() && fbTok.startsWith("EAA") && !pageId.isEmpty()) {
                Map<String, String> hdr = new HashMap<>();
                hdr.put("Authorization", "Bearer " + fbTok);
                JSONObject body = new JSONObject()
                        .put("title", caption.length() > 80 ? caption.substring(0, 80) : caption)
                        .put("description", caption);
                HttpJson.Resp r = HttpJson.postJson(
                        "https://graph-video.facebook.com/v20.0/" + URLEncoder.encode(pageId, "UTF-8") + "/videos?access_token=" + URLEncoder.encode(fbTok, "UTF-8"),
                        hdr, body.toString(), 20000);
                if (r.ok && r.body != null && r.body.contains("\"id\"")) {
                    String fid = new JSONObject(r.body).optString("id", "");
                    return out.put("ok", true).put("message", "Uploaded to Facebook Page: https://www.facebook.com/watch/?v=" + fid);
                }
            }
            // 2. GeckoView Browser Cookies Upload fallback
            if (GeckoBrowserEngine.hasCookieInVault(db, "facebook.com", "c_user")
                    || GeckoBrowserEngine.hasCookieInVault(db, "facebook.com", "xs")) {
                JSONObject fbBrow = uploadViaGeckoBrowser(db, "facebook", mp4, "", caption);
                if (fbBrow.optBoolean("ok", false)) return fbBrow;
                if (!fbBrow.optString("error", "").isEmpty()) return fbBrow;
            }
            return out.put("ok", false).put("error", "Facebook not signed in (connect Meta/FB MCP or tap Browser Sign-In in Studio Upload Providers).");
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    private static JSONObject uploadViaGeckoBrowser(JarvisDbHelper db, String platform, File mp4, String title, String caption) {
        JSONObject out = new JSONObject();
        try {
            JarvisRuntimeHost host = JarvisRuntimeHost.getIfCreated();
            AgentNativeEngine.BrowserBridge bb = host != null ? host.getBrowserBridge() : null;
            if (bb == null) {
                return out.put("ok", false).put("error", "GeckoView browser not available in this context.");
            }
            String targetUrl = "youtube".equals(platform)
                    ? "https://studio.youtube.com/"
                    : ("facebook".equals(platform) ? "https://www.facebook.com/reels/create" : "https://www.instagram.com/");
            JSONObject snap = new JSONObject(bb.runBrowserAction("open", targetUrl, "headless", "", ""));
            Thread.sleep(1800);
            String gate = snap.optString("gate", "");
            if ("captcha_gate".equals(gate)) {
                return out.put("ok", false).put("error", platform + " requested CAPTCHA/human verification — open Browser Sign-In to complete.");
            }
            if ("login_required".equals(gate)) {
                return out.put("ok", false).put("error", platform + " browser session expired — sign in again in Studio Upload Providers.");
            }
            if ("youtube".equals(platform)) {
                bb.runBrowserAction("eval", targetUrl, "headless", "",
                        "(function(){var b=Array.from(document.querySelectorAll('button,[role=button]')).find(function(e){var t=(e.innerText||e.getAttribute('aria-label')||'').toLowerCase();return t.includes('create')||t.includes('upload');});if(b)b.click();return !!b;})()");
                Thread.sleep(900);
            } else if ("instagram".equals(platform)) {
                bb.runBrowserAction("eval", targetUrl, "headless", "",
                        "(function(){var b=Array.from(document.querySelectorAll('a,button,[role=button]')).find(function(e){var t=(e.innerText||e.getAttribute('aria-label')||'').toLowerCase();return t.includes('create')||t.includes('new post');});if(b)b.click();return !!b;})()");
                Thread.sleep(900);
            }
            JSONObject upRes = new JSONObject(bb.runBrowserAction("upload_file", targetUrl, "headless", mp4.getAbsolutePath(), ""));
            if (!upRes.optBoolean("ok", false)) {
                return out.put("ok", false).put("error", platform + " web uploader waiting for upload dialog: " + upRes.optString("error", "Open Browser Sign-In to verify UI."));
            }
            Thread.sleep(2200);
            // Populate caption/title & attempt Next/Share/Publish progression cleanly
            String fillMeta = "(function(t,c){"
                    + "var inputs=Array.from(document.querySelectorAll('textarea,[contenteditable=true],[aria-label*=\"caption\"],[aria-label*=\"title\"]'));"
                    + "if(inputs[0]){inputs[0].focus();if(inputs[0].isContentEditable)inputs[0].textContent=(t||c);else inputs[0].value=(t||c);inputs[0].dispatchEvent(new Event('input',{bubbles:true}));}"
                    + "if(inputs[1]&&c){inputs[1].focus();if(inputs[1].isContentEditable)inputs[1].textContent=c;else inputs[1].value=c;inputs[1].dispatchEvent(new Event('input',{bubbles:true}));}"
                    + "var nxt=Array.from(document.querySelectorAll('button,[role=button]')).filter(function(b){var x=(b.innerText||'').toLowerCase();return !b.disabled&&(x==='next'||x==='share'||x==='post'||x==='publish');});"
                    + "if(nxt.length){nxt[nxt.length-1].click();return {advanced:true};}"
                    + "return {attached:true};"
                    + "})(" + JSONObject.quote(title == null ? "" : title) + "," + JSONObject.quote(caption == null ? "" : caption) + ")";
            bb.runBrowserAction("eval", targetUrl, "headless", "", fillMeta);
            Thread.sleep(2500);
            return out.put("ok", true).put("message", "Uploaded via Jarvis Browser Cookies (" + platform + ")");
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    private static String stageVideoToBridge(String bridgeUrl, File mp4) {
        try {
            URL url = new URL(bridgeUrl.replaceAll("/+$", "") + "/api/social/stage_video?name=" + URLEncoder.encode(mp4.getName(), "UTF-8"));
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(4000);
            c.setReadTimeout(45000);
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(mp4.length());
            c.setRequestProperty("Content-Type", "video/mp4");
            try (OutputStream os = c.getOutputStream(); FileInputStream fis = new FileInputStream(mp4)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
            }
            if (c.getResponseCode() == 200) {
                byte[] resp = c.getInputStream().readAllBytes();
                JSONObject r = new JSONObject(new String(resp, StandardCharsets.UTF_8));
                return r.optString("path", "");
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static boolean isAppInstalled(Context ctx, String pkg) {
        try {
            ctx.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
