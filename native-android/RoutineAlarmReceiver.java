package com.sagar.dailyroutine;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;

import androidx.core.app.NotificationCompat;

/** Fired by AlarmManager (works with app closed) and by notification buttons (Snooze / Stop). */
public class RoutineAlarmReceiver extends BroadcastReceiver {

    public static final String ACTION_FIRE = "com.sagar.dailyroutine.action.FIRE";
    public static final String ACTION_SNOOZE = "com.sagar.dailyroutine.action.SNOOZE";
    public static final String ACTION_STOP = "com.sagar.dailyroutine.action.STOP";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();

        if (ACTION_STOP.equals(action)) {
            AlarmRingService.stop(context);
            return;
        }
        if (ACTION_SNOOZE.equals(action)) {
            AlarmRingService.snooze(context, 5);
            return;
        }
        if (!ACTION_FIRE.equals(action)) return;

        RoutineScheduler.ensureChannels(context);
        String type = intent.getStringExtra("type");
        String taskId = intent.getStringExtra("taskId");
        String title = intent.getStringExtra("title");
        String body = intent.getStringExtra("body");
        String time = intent.getStringExtra("time");
        if (type == null) type = "";
        if (taskId == null) taskId = "";
        if (title == null || title.isEmpty()) title = "Daily Routine";
        if (body == null) body = "";
        if (time == null) time = "";

        try {
            boolean done = RoutineScheduler.isDoneToday(context, taskId);
            if ("task".equals(type) || "sa".equals(type) || "snooze".equals(type)) {
                if (!done) {
                    AlarmRingService.start(context, taskId, title, body, time);
                }
            } else if ("nag".equals(type)) {
                if (!done) {
                    String t12 = RoutineScheduler.fmt12(time);
                    postMissedNotification(context,
                            10000 + (taskId.hashCode() & 0xffff),
                            "Missed Task Alert \u2022 Daily Routine",
                            t12 + " a \"" + title + "\" kajta miss/pending ache! Update dao.");
                }
            }
        } finally {
            // always program the next occurrence / next nag
            try {
                RoutineScheduler.scheduleAll(context);
            } catch (Exception ignored) {}
        }
    }

    /** Heads-up notification that uses the phone's NOTIFICATION sound/volume (via high-importance channel). */
    public static void postMissedNotification(Context ctx, int id, String title, String text) {
        try {
            RoutineScheduler.ensureChannels(ctx);
            int idx = RoutineScheduler.notifSoundIdx(ctx);

            Intent open = new Intent(ctx, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(ctx, id, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | RoutineScheduler.immutableFlag());

            NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, RoutineScheduler.MISSED_CHANNEL_PREFIX + idx)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_REMINDER)
                    .setAutoCancel(true)
                    .setContentIntent(pi);

            if (Build.VERSION.SDK_INT < 26) {
                Uri uri = RoutineScheduler.pickUri(ctx, RingtoneManager.TYPE_NOTIFICATION, idx);
                b.setSound(uri);
                b.setVibrate(new long[]{0, 400, 200, 400});
            }

            Notification n = b.build();
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(id, n);
        } catch (Exception ignored) {}
    }
}
