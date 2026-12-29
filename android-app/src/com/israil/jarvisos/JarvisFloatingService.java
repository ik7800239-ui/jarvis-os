package com.israil.jarvisos;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Persistent Foreground Background-Worker & Optional Floating Orb Service.
 * Keeps active AI agent turns, terminal sessions, video renders, and daily social uploads
 * alive even when user switches to Recent Apps or presses Home/Back.
 */
public class JarvisFloatingService extends Service {
    public static final String ACTION_KEEPALIVE = "com.israil.jarvisos.KEEPALIVE";
    public static final String ACTION_SHOW_OVERLAY = "com.israil.jarvisos.SHOW_OVERLAY";
    public static final String ACTION_HIDE_OVERLAY = "com.israil.jarvisos.HIDE_OVERLAY";
    public static final String ACTION_UPDATE_PET = "com.israil.jarvisos.UPDATE_PET";
    public static final String ACTION_TASK_STATUS = "com.israil.jarvisos.TASK_STATUS";
    public static final String ACTION_RUN_DAILY_SOCIAL = "com.israil.jarvisos.RUN_DAILY_SOCIAL";
    public static final String ACTION_STOP_IF_IDLE = "com.israil.jarvisos.STOP_IF_IDLE";

    private WindowManager wm;
    private PetOrbView orbView;
    private LinearLayout cardView;
    private WindowManager.LayoutParams orbParams;
    private WindowManager.LayoutParams cardParams;
    private JarvisRuntimeHost host;
    private JarvisDbHelper db;
    private AgentNativeEngine engine;
    private boolean cardVisible = false;
    private boolean orbAttached = false;

    @Override
    public void onCreate() {
        super.onCreate();
        host = JarvisRuntimeHost.get(this);
        db = host.db;
        engine = host.engine;
        startForegroundNotification("JarvisOS Active", "Background worker & scheduler ready");
        if (Settings.canDrawOverlays(this) && "1".equals(db.getSetting("floating_overlay_enabled", "0"))) {
            setupOverlay();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : "";
        if (ACTION_SHOW_OVERLAY.equals(action)) {
            db.setSetting("floating_overlay_enabled", "1");
            if (Settings.canDrawOverlays(this) && !orbAttached) {
                setupOverlay();
            }
        } else if (ACTION_HIDE_OVERLAY.equals(action)) {
            db.setSetting("floating_overlay_enabled", "0");
            removeOverlay();
            stopSelfIfIdle();
        } else if (ACTION_STOP_IF_IDLE.equals(action)) {
            stopSelfIfIdle();
        } else if (ACTION_UPDATE_PET.equals(action)) {
            if (orbView != null) orbView.applyPetJson(db.getSetting("active_pet", "{}"));
        } else if (ACTION_TASK_STATUS.equals(action)) {
            String title = intent.getStringExtra("title");
            String body = intent.getStringExtra("body");
            startForegroundNotification(
                    title != null && !title.isEmpty() ? title : "JarvisOS Active",
                    body != null && !body.isEmpty() ? body : "Background tasks running");
        } else if (ACTION_RUN_DAILY_SOCIAL.equals(action)) {
            host.beginBackgroundJob("JarvisOS Social Auto", "Running scheduled Instagram & YouTube uploads...");
            startForegroundNotification("JarvisOS Social Auto", "Running scheduled Instagram & YouTube uploads...");
            new Thread(() -> {
                try {
                    JarvisSocialEngine.runDueTodayPosts(JarvisFloatingService.this, db, engine, 2);
                    MainActivity.dispatchSocialUpdatedToUi();
                } catch (Exception ignored) {
                } finally {
                    JarvisDailyReceiver.rescheduleDailyAlarm(JarvisFloatingService.this, db);
                    JarvisDailyReceiver.scheduleWaitingNetUploadJobIfNeeded(JarvisFloatingService.this, db);
                    try {
                        String activeP = db.getSetting("active_provider", "");
                        if (!"antigravity".equals(activeP) && !"agy".equals(activeP)
                                && !"1".equals(db.getSetting("auto_wake_termux", "0"))) {
                            engine.releaseBridgeWakeLockIfIdle();
                        }
                    } catch (Throwable ignored) {}
                    host.endBackgroundJob("Daily upload finished");
                    stopSelfIfIdle();
                }
            }, "jarvis-daily-social").start();
        }
        if (host.shouldKeepBackgroundService() || orbAttached) {
            return START_STICKY;
        }
        return START_NOT_STICKY;
    }

    private void stopSelfIfIdle() {
        if (host != null && !host.shouldKeepBackgroundService() && !orbAttached) {
            try { stopForeground(true); } catch (Throwable ignored) {}
            stopSelf();
        }
    }

    private void startForegroundNotification(String title, String body) {
        String cid = "jarvisos_float";
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(cid, "JarvisOS Background & Overlay", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, cid) : new Notification.Builder(this);
        Notification n = nb.setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(R.drawable.ic_jarvis_os)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        startForeground(701, n);
    }

    private void setupOverlay() {
        if (orbAttached) return;
        try {
            wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm == null) return;
            int type = Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE;

            orbView = new PetOrbView(this);
            orbView.applyPetJson(db.getSetting("active_pet", "{}"));
            int sz = (int) (68 * getResources().getDisplayMetrics().density);
            orbParams = new WindowManager.LayoutParams(sz, sz, type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
            orbParams.gravity = Gravity.TOP | Gravity.START;
            orbParams.x = 24;
            orbParams.y = 260;

            orbView.setOnTouchListener(new View.OnTouchListener() {
                int initX, initY;
                float touchX, touchY;
                boolean moved = false;

                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            initX = orbParams.x;
                            initY = orbParams.y;
                            touchX = e.getRawX();
                            touchY = e.getRawY();
                            moved = false;
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            int dx = (int) (e.getRawX() - touchX);
                            int dy = (int) (e.getRawY() - touchY);
                            if (Math.abs(dx) > 10 || Math.abs(dy) > 10) moved = true;
                            orbParams.x = initX + dx;
                            orbParams.y = initY + dy;
                            wm.updateViewLayout(orbView, orbParams);
                            return true;
                        case MotionEvent.ACTION_UP:
                            if (!moved) toggleMiniCard();
                            return true;
                    }
                    return false;
                }
            });
            wm.addView(orbView, orbParams);
            buildMiniCard(type);
            orbAttached = true;
        } catch (Throwable ignored) {}
    }

    private void removeOverlay() {
        try {
            if (wm != null) {
                if (orbAttached && orbView != null) wm.removeView(orbView);
                if (cardVisible && cardView != null) wm.removeView(cardView);
            }
        } catch (Throwable ignored) {}
        orbAttached = false;
        cardVisible = false;
        orbView = null;
        cardView = null;
    }

    private void buildMiniCard(int type) {
        cardView = new LinearLayout(this);
        cardView.setOrientation(LinearLayout.VERTICAL);
        cardView.setBackgroundColor(Color.parseColor("#EE081022"));
        int pad = (int) (14 * getResources().getDisplayMetrics().density);
        cardView.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("JarvisOS Quick Talk");
        title.setTextColor(Color.parseColor("#22d3ee"));
        title.setTextSize(15f);
        cardView.addView(title);

        final TextView output = new TextView(this);
        output.setText("Ask anything or run commands (Zero-Amnesia synced)...");
        output.setTextColor(Color.parseColor("#e2e8f0"));
        output.setPadding(0, 12, 0, 12);
        cardView.addView(output);

        final EditText input = new EditText(this);
        input.setHint("Type ask or command...");
        input.setHintTextColor(Color.parseColor("#94a3b8"));
        input.setTextColor(Color.WHITE);
        cardView.addView(input);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button btnSend = new Button(this);
        btnSend.setText("Send");
        Button btnOpen = new Button(this);
        btnOpen.setText("Full App");
        Button btnHide = new Button(this);
        btnHide.setText("Hide Orb");
        row.addView(btnSend);
        row.addView(btnOpen);
        row.addView(btnHide);
        cardView.addView(row);

        btnSend.setOnClickListener(v -> {
            String q = input.getText().toString().trim();
            if (q.isEmpty()) return;
            input.setText("");
            output.setText("Thinking & running tools...");
            new Thread(() -> {
                host.acquireWorkLocks();
                try {
                    String tid = db.listThreads("").length() > 0
                            ? db.listThreads("").getJSONObject(0).getString("id")
                            : db.createThread("Quick Floating Chat", "default", "jarvis_os", "", "").getString("id");
                    String ans = engine.runTurnSync(tid, q, null, null).optString("content", "Done");
                    output.post(() -> output.setText(ans));
                } catch (Exception ex) {
                    output.post(() -> output.setText("Error: " + ex.getMessage()));
                } finally {
                    host.releaseWorkLocks();
                }
            }).start();
        });
        btnOpen.setOnClickListener(v -> {
            toggleMiniCard();
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        });
        btnHide.setOnClickListener(v -> {
            db.setSetting("floating_overlay_enabled", "0");
            removeOverlay();
            stopSelfIfIdle();
        });

        cardParams = new WindowManager.LayoutParams(
                (int) (310 * getResources().getDisplayMetrics().density),
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
        );
        cardParams.gravity = Gravity.CENTER;
    }

    private void toggleMiniCard() {
        if (wm == null || cardView == null) return;
        if (cardVisible) {
            wm.removeView(cardView);
            cardVisible = false;
        } else {
            wm.addView(cardView, cardParams);
            cardVisible = true;
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Only stay alive if an agent turn, render, upload, or orb is actively running
        if (host != null && !host.shouldKeepBackgroundService() && !orbAttached) {
            try { stopForeground(true); } catch (Throwable ignored) {}
            stopSelf();
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        removeOverlay();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
