package com.sagar.dailyroutine;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;

import androidx.core.app.NotificationCompat;

/**
 * Foreground service that rings the alarm: loops a sound on the ALARM stream
 * (phone alarm volume, not media volume), vibrates, wakes the screen via full-screen intent.
 */
public class AlarmRingService extends Service {

    public static final String ACTION_START = "com.sagar.dailyroutine.action.RING_START";
    public static final int NOTIF_ID = 4242;
    private static final long AUTO_STOP_MS = 2L * 60L * 1000L;

    // state read by MainActivity bridge (same process)
    public static volatile boolean ringing = false;
    public static volatile String ringTaskId = "";
    public static volatile String ringTitle = "";
    public static volatile String ringBody = "";
    public static volatile String ringTime = "";
    public static volatile long ringStartedAt = 0L;

    private MediaPlayer player;
    private Vibrator vibrator;
    private PowerManager.WakeLock wakeLock;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable autoStop = new Runnable() {
        @Override
        public void run() {
            onTimeout();
        }
    };

    // ------------------------------------------------------------------ static helpers

    public static void start(Context ctx, String taskId, String title, String body, String hhmm) {
        Intent i = new Intent(ctx, AlarmRingService.class);
        i.setAction(ACTION_START);
        i.putExtra("taskId", taskId == null ? "" : taskId);
        i.putExtra("title", title == null ? "" : title);
        i.putExtra("body", body == null ? "" : body);
        i.putExtra("time", hhmm == null ? "" : hhmm);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception e) {
            // Fallback: at least show a loud heads-up notification
            RoutineAlarmReceiver.postMissedNotification(ctx, 4300,
                    "Daily Routine Alarm \u2022 " + RoutineScheduler.fmt12(hhmm),
                    (title == null ? "" : title) + " - Update dao kajta korecho ki na");
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, AlarmRingService.class));
        } catch (Exception ignored) {}
    }

    public static void snooze(Context ctx, int minutes) {
        if (ringing) {
            RoutineScheduler.addSnooze(ctx, ringTaskId, ringTitle, ringBody, ringTime, minutes);
        }
        stop(ctx);
    }

    // ------------------------------------------------------------------ service

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !ACTION_START.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }

        RoutineScheduler.ensureChannels(this);

        ringTaskId = nz(intent.getStringExtra("taskId"));
        ringTitle = nz(intent.getStringExtra("title"));
        ringBody = nz(intent.getStringExtra("body"));
        ringTime = nz(intent.getStringExtra("time"));
        ringStartedAt = System.currentTimeMillis();
        ringing = true;

        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            // could not enter foreground -> still try to ring
        }

        acquireWakeLock();
        startSound();
        startVibration();

        handler.removeCallbacks(autoStop);
        handler.postDelayed(autoStop, AUTO_STOP_MS);
        return START_NOT_STICKY;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onDestroy() {
        handler.removeCallbacks(autoStop);
        stopSound();
        stopVibration();
        releaseWakeLock();
        ringing = false;
        try {
            stopForeground(true);
        } catch (Exception ignored) {}
        super.onDestroy();
    }

    private void onTimeout() {
        // nobody stopped the alarm in 2 minutes -> leave a missed notification
        String t12 = RoutineScheduler.fmt12(ringTime);
        RoutineAlarmReceiver.postMissedNotification(this, 4301,
                "Missed Alarm \u2022 Daily Routine",
                (t12.isEmpty() ? "" : t12 + " ") + ringTitle + " - Update dao kajta korecho ki na");
        stopSelf();
    }

    // ------------------------------------------------------------------ notification

    private Notification buildNotification() {
        int imm = RoutineScheduler.immutableFlag();

        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 21, open, PendingIntent.FLAG_UPDATE_CURRENT | imm);

        Intent snooze = new Intent(this, RoutineAlarmReceiver.class);
        snooze.setAction(RoutineAlarmReceiver.ACTION_SNOOZE);
        PendingIntent snoozePi = PendingIntent.getBroadcast(this, 22, snooze, PendingIntent.FLAG_UPDATE_CURRENT | imm);

        Intent stop = new Intent(this, RoutineAlarmReceiver.class);
        stop.setAction(RoutineAlarmReceiver.ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getBroadcast(this, 23, stop, PendingIntent.FLAG_UPDATE_CURRENT | imm);

        String t12 = RoutineScheduler.fmt12(ringTime);
        String text = (t12.isEmpty() ? "" : t12 + " \u2022 ") + "Update dao kajta korecho ki na";

        return new NotificationCompat.Builder(this, RoutineScheduler.RING_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(ringTitle.isEmpty() ? "Daily Routine" : ringTitle)
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setContentIntent(openPi)
                .setFullScreenIntent(openPi, true)
                .addAction(0, "Snooze 5m", snoozePi)
                .addAction(0, "Stop", stopPi)
                .build();
    }

    // ------------------------------------------------------------------ sound / vibration / wakelock

    private void startSound() {
        stopSound();
        Uri uri = RoutineScheduler.pickUri(this, RingtoneManager.TYPE_ALARM, RoutineScheduler.alarmSoundIdx(this));
        if (!tryPlay(uri)) {
            tryPlay(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM));
        }
    }

    private boolean tryPlay(Uri uri) {
        if (uri == null) return false;
        MediaPlayer mp = null;
        try {
            mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            mp.setDataSource(this, uri);
            mp.setLooping(true);
            mp.prepare();
            mp.start();
            player = mp;
            return true;
        } catch (Exception e) {
            try {
                if (mp != null) mp.release();
            } catch (Exception ignored) {}
            return false;
        }
    }

    private void stopSound() {
        if (player != null) {
            try {
                if (player.isPlaying()) player.stop();
            } catch (Exception ignored) {}
            try {
                player.release();
            } catch (Exception ignored) {}
            player = null;
        }
    }

    @SuppressWarnings("deprecation")
    private void startVibration() {
        try {
            vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (vibrator == null || !vibrator.hasVibrator()) return;
            long[] pattern = new long[]{0, 700, 500};
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
            } else {
                vibrator.vibrate(pattern, 0);
            }
        } catch (Exception ignored) {}
    }

    private void stopVibration() {
        try {
            if (vibrator != null) vibrator.cancel();
        } catch (Exception ignored) {}
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DailyRoutine:Ring");
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire(AUTO_STOP_MS + 10000L);
            }
        } catch (Exception ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {}
        wakeLock = null;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
