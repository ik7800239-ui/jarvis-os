package com.israil.jarvisos;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Receives cross-app coding/project tasks from companion JARVIS AI (com.example.jarvis),
 * runs them on JarvisOS's native multi-provider/agy engine in the same SQLite thread history,
 * and broadcasts structured completion back to JARVIS AI while keeping both apps independent.
 */
public class JarvisCoderReceiver extends BroadcastReceiver {
    public static final String ACTION_RUN_CODER_TASK = "com.israil.jarvisos.ACTION_RUN_CODER_TASK";
    public static final String ACTION_CODER_RESULT = "com.example.jarvis.ACTION_CODER_RESULT";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_RUN_CODER_TASK.equals(intent.getAction())) return;
        final String prompt = safeTrim(intent.getStringExtra("prompt"));
        if (prompt.isEmpty()) return;

        final String taskId = safeTrim(intent.getStringExtra("task_id"));
        final String requestedThreadId = safeTrim(intent.getStringExtra("thread_id"));
        final String project = safeTrim(intent.getStringExtra("project"));
        final String cwd = safeTrim(intent.getStringExtra("cwd"));
        final String providerId = safeTrim(intent.getStringExtra("provider_id"));
        final String modelId = safeTrim(intent.getStringExtra("model_id"));
        final String sourcePkg = safeTrim(intent.getStringExtra("source_pkg"));
        final String callbackAction = safeTrim(intent.getStringExtra("callback_action"));
        final boolean openUi = intent.getBooleanExtra("open_ui", false);

        final PendingResult pending = goAsync();
        final Context appCtx = context.getApplicationContext();

        new Thread(() -> {
            PowerManager.WakeLock wl = null;
            String threadId = requestedThreadId;
            boolean ok = false;
            String replyText = "";
            String usedProvider = "";
            String usedModel = "";
            String errMsg = "";
            try {
                try {
                    PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JarvisOS:CoderLink");
                        wl.setReferenceCounted(false);
                        wl.acquire(180_000L);
                    }
                } catch (Exception ignored) {}

                JarvisDbHelper db = new JarvisDbHelper(appCtx);
                AgentNativeEngine engine = new AgentNativeEngine(appCtx, db, null);

                if (threadId.isEmpty()) {
                    JSONArray threads = db.listThreads("");
                    for (int i = 0; i < threads.length(); i++) {
                        JSONObject th = threads.optJSONObject(i);
                        if (th != null && "jarvis_ai_link".equals(th.optString("backend_source"))) {
                            threadId = th.optString("id", "");
                            break;
                        }
                    }
                    if (threadId.isEmpty()) {
                        String title = "JARVIS AI Coder Link";
                        JSONObject created = db.createThread(
                                title,
                                project.isEmpty() ? (cwd.isEmpty() ? "jarvis-link" : cwd) : project,
                                "jarvis_ai_link",
                                providerId,
                                modelId
                        );
                        threadId = created.optString("id", "");
                    }
                }

                String effectivePrompt = cwd.isEmpty()
                        ? prompt
                        : ("[Workspace CWD: " + cwd + "]\n" + prompt);

                if (openUi) {
                    Intent uiIntent = new Intent(appCtx, MainActivity.class);
                    uiIntent.setAction(ACTION_RUN_CODER_TASK);
                    uiIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                    uiIntent.putExtra("thread_id", threadId);
                    uiIntent.putExtra("prompt", effectivePrompt);
                    uiIntent.putExtra("task_id", taskId);
                    appCtx.startActivity(uiIntent);
                }

                JSONObject msg = engine.runTurnSync(
                        threadId,
                        effectivePrompt,
                        providerId.isEmpty() ? null : providerId,
                        modelId.isEmpty() ? null : modelId,
                        "[]",
                        null
                );
                replyText = msg.optString("content", "");
                usedProvider = msg.optString("provider", "");
                usedModel = msg.optString("model", "");
                ok = !replyText.trim().isEmpty();
                MainActivity.notifyExternalCoderThreadUpdate(threadId);
            } catch (Throwable t) {
                errMsg = String.valueOf(t.getMessage());
            } finally {
                try {
                    Intent cb = new Intent(callbackAction.isEmpty() ? ACTION_CODER_RESULT : callbackAction);
                    if (!sourcePkg.isEmpty()) cb.setPackage(sourcePkg);
                    else cb.setPackage("com.example.jarvis");
                    cb.putExtra("task_id", taskId);
                    cb.putExtra("thread_id", threadId);
                    cb.putExtra("ok", ok);
                    cb.putExtra("reply", ok ? replyText : ("JarvisOS error: " + errMsg));
                    cb.putExtra("error", errMsg);
                    cb.putExtra("provider", usedProvider);
                    cb.putExtra("model", usedModel);
                    appCtx.sendBroadcast(cb);
                } catch (Exception ignored) {}
                if (wl != null) {
                    try { if (wl.isHeld()) wl.release(); } catch (Exception ignored) {}
                }
                pending.finish();
            }
        }, "jarvisos-coder-link").start();
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }
}
