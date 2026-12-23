package com.israil.jarvisos;

import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Process-lifetime runtime host shared across MainActivity, JarvisFloatingService,
 * BroadcastReceivers, and JobServices so switching to Recent Apps or pressing Back
 * NEVER stops running agent tasks, active PTY sessions, or media rendering.
 */
public class JarvisRuntimeHost {
    private static volatile JarvisRuntimeHost instance;

    public final Context appCtx;
    public final JarvisDbHelper db;
    public final JarvisPty ptyManager;
    public final AgentNativeEngine engine;

    private final Object lock = new Object();
    private volatile boolean generating = false;
    private volatile String activeThreadId = "";
    private volatile String activePrompt = "";
    private volatile long activeStartedMs = 0L;
    private volatile String lastCompletedThreadId = "";
    private volatile long lastCompletedAt = 0L;
    private volatile String lastStatusLine = "Ready";
    private final List<JSONObject> bufferedEvents = new ArrayList<>();

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private JarvisRuntimeHost(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
        this.db = new JarvisDbHelper(this.appCtx);
        this.ptyManager = new JarvisPty(this.appCtx);
        this.engine = new AgentNativeEngine(this.appCtx, this.db, null);
    }

    public static JarvisRuntimeHost get(Context ctx) {
        if (instance == null) {
            synchronized (JarvisRuntimeHost.class) {
                if (instance == null) {
                    instance = new JarvisRuntimeHost(ctx);
                }
            }
        }
        return instance;
    }

    public static JarvisRuntimeHost getIfCreated() {
        return instance;
    }

    public void attachBrowserBridge(AgentNativeEngine.BrowserBridge bridge) {
        engine.setBrowserBridge(bridge);
    }

    public void acquireWorkLocks() {
        synchronized (lock) {
            try {
                if (wakeLock == null) {
                    PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JarvisOS:AgentTurnWake");
                        wakeLock.setReferenceCounted(false);
                    }
                }
                if (wakeLock != null && !wakeLock.isHeld()) {
                    wakeLock.acquire(25 * 60 * 1000L);
                }
            } catch (Throwable ignored) {}
            try {
                if (wifiLock == null) {
                    WifiManager wm = (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        int mode = Build.VERSION.SDK_INT >= 29
                                ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                                : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                        wifiLock = wm.createWifiLock(mode, "JarvisOS:AgentWifi");
                        wifiLock.setReferenceCounted(false);
                    }
                }
                if (wifiLock != null && !wifiLock.isHeld()) {
                    wifiLock.acquire();
                }
            } catch (Throwable ignored) {}
        }
    }

    public void releaseWorkLocks() {
        synchronized (lock) {
            try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
            try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) {}
        }
    }

    public void ensureForegroundServiceAlive(String title, String body) {
        try {
            Intent svc = new Intent(appCtx, JarvisFloatingService.class);
            svc.setAction(JarvisFloatingService.ACTION_TASK_STATUS);
            svc.putExtra("title", title != null ? title : "JarvisOS Active");
            svc.putExtra("body", body != null ? body : "Background tasks & scheduler active");
            if (Build.VERSION.SDK_INT >= 26) appCtx.startForegroundService(svc);
            else appCtx.startService(svc);
        } catch (Throwable ignored) {}
    }

    public void startBackgroundTurn(String threadId, String prompt, String prov, String mod, String attsJson, boolean isRegen) {
        synchronized (lock) {
            generating = true;
            activeThreadId = threadId == null ? "" : threadId;
            activePrompt = prompt == null ? "" : prompt;
            activeStartedMs = System.currentTimeMillis();
            lastStatusLine = "Accomplishing...";
            bufferedEvents.clear();
        }
        acquireWorkLocks();
        String shortP = activePrompt.replaceAll("\\s+", " ").trim();
        if (shortP.length() > 48) shortP = shortP.substring(0, 48) + "...";
        ensureForegroundServiceAlive("JarvisOS Running", shortP.isEmpty() ? "Working in background..." : shortP);

        new Thread(() -> {
            try {
                AgentNativeEngine.TurnProgressListener listener = (tid, ev) -> {
                    recordEvent(ev);
                    MainActivity.dispatchLiveEventToUi(tid, ev);
                };
                JSONObject msg = isRegen
                        ? engine.regenerateLastTurnSync(threadId, prov, mod, listener)
                        : engine.runTurnSync(threadId, prompt, prov, mod, attsJson, listener);
                synchronized (lock) {
                    generating = false;
                    lastCompletedThreadId = threadId == null ? "" : threadId;
                    lastCompletedAt = System.currentTimeMillis();
                    lastStatusLine = "Completed";
                }
                ensureForegroundServiceAlive("JarvisOS Active", "Task finished cleanly — tap to open");
                MainActivity.dispatchTurnDoneToUi(msg);
            } catch (Exception e) {
                synchronized (lock) {
                    generating = false;
                    lastCompletedThreadId = threadId == null ? "" : threadId;
                    lastCompletedAt = System.currentTimeMillis();
                    lastStatusLine = "Stopped / Error";
                }
                ensureForegroundServiceAlive("JarvisOS Active", "Ready");
                MainActivity.dispatchTurnErrorToUi(e.getMessage() != null ? e.getMessage() : "Turn error");
            } finally {
                releaseWorkLocks();
            }
        }, "jarvis-svc-turn").start();
    }

    public void stopGeneration() {
        engine.cancelTurn();
        synchronized (lock) {
            generating = false;
            lastStatusLine = "Stopping...";
        }
        releaseWorkLocks();
        ensureForegroundServiceAlive("JarvisOS Active", "Ready");
    }

    private void recordEvent(JSONObject ev) {
        if (ev == null) return;
        synchronized (lock) {
            String type = ev.optString("type", "");
            if ("tool_start".equals(type)) {
                lastStatusLine = "Running: " + ev.optString("tool", "tool");
                ensureForegroundServiceAlive("JarvisOS Running", lastStatusLine);
            } else if ("notice".equals(type)) {
                lastStatusLine = ev.optString("text", "Working...");
            }
            if ("delta".equals(type) && !bufferedEvents.isEmpty()) {
                JSONObject tail = bufferedEvents.get(bufferedEvents.size() - 1);
                if ("delta".equals(tail.optString("type"))) {
                    try {
                        String merged = tail.optString("text", "") + ev.optString("text", "");
                        if (merged.length() > 16000) merged = merged.substring(merged.length() - 16000);
                        tail.put("text", merged);
                        return;
                    } catch (Exception ignored) {}
                }
            }
            bufferedEvents.add(ev);
            while (bufferedEvents.size() > 140) bufferedEvents.remove(0);
        }
    }

    public boolean isGenerating() {
        return generating;
    }

    public JSONObject getRuntimeSnapshotJson() {
        JSONObject out = new JSONObject();
        synchronized (lock) {
            try {
                out.put("generating", generating);
                out.put("active_thread_id", activeThreadId);
                out.put("active_prompt", activePrompt);
                out.put("started_ms", activeStartedMs);
                out.put("last_completed_thread_id", lastCompletedThreadId);
                out.put("last_completed_at", lastCompletedAt);
                out.put("status_line", lastStatusLine);
                JSONArray evs = new JSONArray();
                for (JSONObject e : bufferedEvents) evs.put(e);
                out.put("buffered_events", evs);
            } catch (Exception ignored) {}
        }
        return out;
    }
}
