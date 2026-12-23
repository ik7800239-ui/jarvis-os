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
        } catch (Exception ignored) {}
        jobFinished(params, false);
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
