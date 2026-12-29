package com.israil.jarvisos;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Intent;
import android.os.Build;

/**
 * OS-persisted JobScheduler safeguard so daily queued Instagram & YouTube uploads
 * continue reliably across reboots and OEM Doze throttling.
 */
public class JarvisDailyJobService extends JobService {
    public static final int JOB_ID = 5141;

    @Override
    public boolean onStartJob(JobParameters params) {
        try {
            Intent svc = new Intent(this, JarvisFloatingService.class);
            svc.setAction(JarvisFloatingService.ACTION_RUN_DAILY_SOCIAL);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
            jobFinished(params, false);
            return false;
        } catch (Exception fgsBlocked) {
            new Thread(() -> {
                JarvisRuntimeHost host = null;
                try {
                    host = JarvisRuntimeHost.get(JarvisDailyJobService.this);
                    host.beginBackgroundJob("JarvisOS Social Auto", "Running scheduled IG & YouTube uploads...");
                    JarvisSocialEngine.runDueTodayPosts(JarvisDailyJobService.this, host.db, host.engine, 2);
                    MainActivity.dispatchSocialUpdatedToUi();
                } catch (Exception ignored) {
                } finally {
                    if (host != null) {
                        JarvisDailyReceiver.rescheduleDailyAlarm(JarvisDailyJobService.this, host.db);
                        JarvisDailyReceiver.scheduleWaitingNetUploadJobIfNeeded(JarvisDailyJobService.this, host.db);
                        try {
                            String activeP = host.db.getSetting("active_provider", "");
                            if (!"antigravity".equals(activeP) && !"agy".equals(activeP)
                                    && !"1".equals(host.db.getSetting("auto_wake_termux", "0"))) {
                                host.engine.releaseBridgeWakeLockIfIdle();
                            }
                        } catch (Throwable ignored) {}
                        host.endBackgroundJob("Daily upload finished");
                    }
                    jobFinished(params, false);
                }
            }, "jarvis-job-social").start();
            return true;
        }
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
