package com.israil.jarvisos;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PersistableBundle;
import android.os.PowerManager;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * Alarm & Boot Receiver for JarvisOS Daily 100-Video Social Auto-Posting (Instagram + YouTube).
 */
public class JarvisDailyReceiver extends BroadcastReceiver {
    public static final String ACTION_DAILY_SOCIAL_RUN = "com.israil.jarvisos.ACTION_DAILY_SOCIAL_RUN";
    public static final int JOB_ID_NET_RETRY = 5142;

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : "";
        JarvisRuntimeHost host = JarvisRuntimeHost.get(context);
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED".equals(action)) {
            rescheduleDailyAlarm(context, host.db);
            scheduleWaitingNetUploadJobIfNeeded(context, host.db);
            return;
        }
        if (ACTION_DAILY_SOCIAL_RUN.equals(action)) {
            PowerManager.WakeLock wl = null;
            try {
                PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvisos:daily_social");
                    wl.acquire(90_000L);
                }
            } catch (Exception ignored) {}
            try {
                Intent svc = new Intent(context, JarvisFloatingService.class);
                svc.setAction(JarvisFloatingService.ACTION_RUN_DAILY_SOCIAL);
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc);
                else context.startService(svc);
            } catch (Exception e) {
                try {
                    JobScheduler js = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
                    if (js != null) {
                        PersistableBundle ex = new PersistableBundle();
                        ex.putBoolean("immediate", true);
                        js.schedule(new JobInfo.Builder(
                                JarvisDailyJobService.JOB_ID + 1,
                                new ComponentName(context, JarvisDailyJobService.class))
                                .setOverrideDeadline(15000L)
                                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                                .setExtras(ex)
                                .build());
                    }
                } catch (Exception ignored) {}
            } finally {
                if (wl != null && wl.isHeld()) {
                    try { wl.release(); } catch (Exception ignored) {}
                }
            }
            rescheduleDailyAlarm(context, host.db);
        }
    }

    public static void rescheduleDailyAlarm(Context ctx, JarvisDbHelper db) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = PendingIntent.getBroadcast(
                ctx, 514, new Intent(ctx, JarvisDailyReceiver.class).setAction(ACTION_DAILY_SOCIAL_RUN),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.cancel(pi);

        boolean enabled = "1".equals(db.getSetting("social_schedule_enabled", "0"));
        if (!enabled) {
            try {
                JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
                if (js != null) js.cancel(JarvisDailyJobService.JOB_ID);
            } catch (Exception ignored) {}
            return;
        }

        String timeStr = db.getSetting("social_schedule_time", "19:00");
        int hour = 19, min = 0;
        try {
            String[] pts = timeStr.split(":");
            hour = Math.max(0, Math.min(23, Integer.parseInt(pts[0].trim())));
            if (pts.length > 1) min = Math.max(0, Math.min(59, Integer.parseInt(pts[1].trim())));
        } catch (Exception ignored) {}

        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, hour);
        cal.set(Calendar.MINUTE, min);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        long now = System.currentTimeMillis();
        if (cal.getTimeInMillis() <= now + 120_000L) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        long triggerAt = cal.getTimeInMillis();

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            } else {
                PendingIntent show = PendingIntent.getActivity(
                        ctx, 515, new Intent(ctx, MainActivity.class),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                am.setAlarmClock(new AlarmManager.AlarmClockInfo(triggerAt, show), pi);
            }
        } catch (SecurityException se) {
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
        }

        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) {
                long delayMs = Math.max(5000L, triggerAt - now);
                js.schedule(new JobInfo.Builder(
                        JarvisDailyJobService.JOB_ID,
                        new ComponentName(ctx, JarvisDailyJobService.class))
                        .setMinimumLatency(delayMs)
                        .setOverrideDeadline(delayMs + 15 * 60_000L)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setPersisted(true)
                        .build());
            }
        } catch (Exception ignored) {}

        String nextStr = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(triggerAt));
        db.setSetting("social_next_alarm", nextStr);
    }

    /**
     * Registers a zero-battery OS-persisted JobScheduler task requiring NETWORK_TYPE_ANY
     * so offline WAITING_NET posts auto-upload the moment internet connectivity returns
     * even when JarvisOS is closed or after device reboot.
     */
    public static void scheduleWaitingNetUploadJob(Context ctx) {
        if (ctx == null) return;
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            PersistableBundle ex = new PersistableBundle();
            ex.putBoolean("waiting_net_retry", true);
            js.schedule(new JobInfo.Builder(
                    JOB_ID_NET_RETRY,
                    new ComponentName(ctx, JarvisDailyJobService.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(3000L)
                    .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .setPersisted(true)
                    .setExtras(ex)
                    .build());
        } catch (Exception ignored) {}
    }

    public static void scheduleWaitingNetUploadJobIfNeeded(Context ctx, JarvisDbHelper db) {
        if (ctx == null || db == null) return;
        try {
            if (db.hasWaitingNetPosts()) {
                scheduleWaitingNetUploadJob(ctx);
            } else {
                JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
                if (js != null) js.cancel(JOB_ID_NET_RETRY);
            }
        } catch (Exception ignored) {}
    }
}
