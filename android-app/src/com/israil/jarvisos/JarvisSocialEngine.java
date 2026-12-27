package com.israil.jarvisos;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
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
        return low.contains("youtu.be/") || low.contains("youtube.com/shorts/") || low.contains("youtube.com/watch?v=");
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

        if (ve.contains("html")) {
            db.setSetting("video_provider", "html_motion");
        } else if (ve.contains("shotcraft") || ve.contains("auto2d") || ve.contains("auto3d")) {
            db.setSetting("video_provider", "auto2d_pro");
        } else if (ve.contains("pollinations")) {
            db.setSetting("video_provider", "pollinations_motion");
        } else if (!ve.isEmpty()) {
            db.setSetting("video_provider", ve);
        } else if (combined.contains("html motion") || combined.contains("waapi") || combined.contains("html5 video")) {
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

        return new JSONObject()
                .put("ok", true)
                .put("kind", "video")
                .put("title", script.title)
                .put("caption", script.fullCaption())
                .put("style_archetype", (cloned != null && cloned.blueprint != null) ? cloned.blueprint.styleArchetype : "motion_graphics")
                .put("caption_style", (cloned != null && cloned.blueprint != null) ? cloned.blueprint.captionStyle : "center_pop")
                .put("motion_style", (cloned != null && cloned.blueprint != null) ? cloned.blueprint.motionStyle : "fast_cut")
                .put("duration_sec", Math.round(rr.durationSec))
                .put("video_path", rr.mp4File.getAbsolutePath())
                .put("video_uri", contentVideoUri.toString())
                .put("thumb_path", rr.thumbFile.getAbsolutePath())
                .put("thumb_uri", contentThumbUri.toString())
                .put("gallery_uri", rr.mediaStoreUri != null ? rr.mediaStoreUri.toString() : "");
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
                String planPrompt = "Create " + count + " distinct, high-retention daily Reel/Shorts video titles & focused angles based on:\n"
                        + "Topic: " + baseTopic + "\n"
                        + (refSummary.isEmpty() ? "" : ("Reference style:\n" + refSummary + "\n"))
                        + "Return STRICT JSON array of strings length " + count + " (or up to " + Math.min(count, 40) + "), no markdown.";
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
                    JSONObject rr = renderSingleStyledVideo(ctx, db, engine, varAngle + (refSummary.isEmpty() ? "" : ("\nStyle: " + refSummary)), referenceUrl, aspect, durationSec);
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

        try {
            if (vPath.isEmpty() || !new File(vPath).isFile()) {
                JSONObject rr = renderSingleStyledVideo(ctx, db, engine,
                        post.optString("topic", title),
                        post.optString("source_ref", ""),
                        post.optInt("aspect", 0),
                        post.optInt("duration_sec", 16));
                vPath = rr.optString("video_path", "");
                vUri = rr.optString("video_uri", "");
                thumbUri = rr.optString("thumb_uri", "");
                if (!rr.optString("caption", "").isEmpty()) caption = rr.optString("caption");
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
                cvFail.put("ig_status", "Video render missing");
                cvFail.put("yt_status", "Video render missing");
                db.updateSocialPost(postId, cvFail);
                return new JSONObject().put("ok", false).put("error", "Video render missing");
            }

            String plats = post.optString("platforms", "instagram,youtube").toLowerCase(Locale.US);
            boolean needIg = plats.contains("instagram") || plats.contains("ig");
            boolean needYt = plats.contains("youtube") || plats.contains("yt");
            if (!needIg && !needYt) needYt = true;

            String igRes = needIg ? "skipped" : "not_requested";
            String ytRes = needYt ? "skipped" : "not_requested";
            boolean igOk = !needIg;
            boolean ytOk = !needYt;

            if (needIg) {
                if (isPlatformAlreadyUploaded(prevIg, "instagram")) {
                    igRes = prevIg;
                    igOk = true;
                } else {
                    JSONObject rIg = uploadToInstagramViaBridgeOrApp(ctx, db, engine, mp4, caption);
                    String msg = rIg.optString("message", rIg.optString("error", "done"));
                    igOk = rIg.optBoolean("ok", false);
                    igRes = igOk ? ("UPLOADED: " + msg) : msg;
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
                }
            }

            boolean allOk = igOk && ytOk;
            ContentValues cv = new ContentValues();
            cv.put("status", allOk ? "UPLOADED" : "FAILED");
            cv.put("ig_status", igRes);
            cv.put("yt_status", ytRes);
            db.updateSocialPost(postId, cv);

            return new JSONObject()
                    .put("ok", allOk)
                    .put("id", postId)
                    .put("status", allOk ? "UPLOADED" : "FAILED")
                    .put("instagram", igRes)
                    .put("youtube", ytRes)
                    .put("video_uri", vUri);
        } catch (Exception ex) {
            ContentValues cvErr = new ContentValues();
            cvErr.put("status", "FAILED");
            cvErr.put("ig_status", prevIg.isEmpty() ? String.valueOf(ex.getMessage()) : prevIg);
            cvErr.put("yt_status", prevYt.isEmpty() ? String.valueOf(ex.getMessage()) : prevYt);
            db.updateSocialPost(postId, cvErr);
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
                    if (res != null && res.length() > 0) return res;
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
            return out.put("ok", false).put("error", "YouTube not signed in with youtube.upload scope (use Google Sign-In in Social Studio).");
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
