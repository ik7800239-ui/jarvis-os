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

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * Alarm & Boot Receiver for JarvisOS Daily 100-Video Social Auto-Posting (Instagram + YouTube).
 */
public class JarvisDailyReceiver extends BroadcastReceiver {
    public static final String ACTION_DAILY_SOCIAL_RUN = "com.israil.jarvisos.ACTION_DAILY_SOCIAL_RUN";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : "";
        JarvisRuntimeHost host = JarvisRuntimeHost.get(context);
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)) {
            rescheduleDailyAlarm(context, host.db);
            return;
        }
        if (ACTION_DAILY_SOCIAL_RUN.equals(action)) {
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
                                .setExtras(ex)
                                .build());
                    }
                } catch (Exception ignored) {}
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
        if (cal.getTimeInMillis() <= now + 5000L) {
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
}
