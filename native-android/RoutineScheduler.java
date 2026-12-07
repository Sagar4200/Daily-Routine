package com.sagar.dailyroutine;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Calendar;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Brain of all native scheduling. Reads the schedule JSON that index.html pushed
 * (SharedPreferences) and programs AlarmManager. Works without WebView.
 */
public final class RoutineScheduler {

    public static final String PREFS = "daily_routine_native";
    public static final String KEY_DATA = "schedule_json";
    public static final String KEY_SNOOZES = "snoozes_json";
    public static final String KEY_ACTIVE = "active_keys";

    public static final String RING_CHANNEL = "dr_ring_v2";
    public static final String MISSED_CHANNEL_PREFIX = "dr_missed_v2_";

    private static final long WINDOW_MS = 48L * 60L * 60L * 1000L;

    private RoutineScheduler() {}

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static int immutableFlag() {
        return Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
    }

    // ------------------------------------------------------------------ channels

    public static void ensureChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        try {
            nm.deleteNotificationChannel("daily_routine_alarm_v1");
            nm.deleteNotificationChannel("daily_routine_missed_v1");
        } catch (Exception ignored) {}

        // Ringing notification: silent channel (sound is played by MediaPlayer on ALARM stream)
        NotificationChannel ring = new NotificationChannel(RING_CHANNEL, "Alarm ringing", NotificationManager.IMPORTANCE_HIGH);
        ring.setDescription("Shown while a Daily Routine alarm is ringing");
        ring.setSound(null, null);
        ring.enableVibration(false);
        nm.createNotificationChannel(ring);

        // Missed-task alerts: 3 channels, one for each notification sound choice (NOTIFICATION stream)
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        for (int i = 0; i < 3; i++) {
            NotificationChannel ch = new NotificationChannel(
                    MISSED_CHANNEL_PREFIX + i,
                    "Missed task alerts " + (i + 1),
                    NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Missed task reminders (notification sound " + (i + 1) + ")");
            ch.enableVibration(true);
            ch.setVibrationPattern(new long[]{0, 400, 200, 400});
            ch.setSound(pickUri(ctx, RingtoneManager.TYPE_NOTIFICATION, i), attrs);
            nm.createNotificationChannel(ch);
        }
    }

    public static Uri pickUri(Context ctx, int type, int idx) {
        Uri def = RingtoneManager.getDefaultUri(type);
        if (def == null) def = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        if (def == null) def = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
        if (idx <= 0) return def;
        try {
            RingtoneManager rm = new RingtoneManager(ctx);
            rm.setType(type);
            Cursor c = rm.getCursor();
            if (c != null && c.getCount() > idx) {
                Uri u = rm.getRingtoneUri(idx);
                if (u != null) return u;
            }
        } catch (Exception ignored) {}
        return def;
    }

    // ------------------------------------------------------------------ data helpers

    public static JSONObject data(Context ctx) {
        try {
            return new JSONObject(prefs(ctx).getString(KEY_DATA, "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public static String todayKey() {
        Calendar c = Calendar.getInstance();
        return String.format(Locale.US, "%04d-%02d-%02d",
                c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
    }

    public static boolean isDoneToday(Context ctx, String taskId) {
        if (taskId == null || taskId.isEmpty()) return false;
        JSONObject d = data(ctx);
        if (!todayKey().equals(d.optString("doneDate", ""))) return false;
        JSONArray a = d.optJSONArray("doneIds");
        if (a == null) return false;
        for (int i = 0; i < a.length(); i++) {
            if (taskId.equals(a.optString(i))) return true;
        }
        return false;
    }

    public static int alarmSoundIdx(Context ctx) {
        return clampIdx(data(ctx).optInt("alarmSoundIdx", 0));
    }

    public static int notifSoundIdx(Context ctx) {
        return clampIdx(data(ctx).optInt("notifSoundIdx", 0));
    }

    private static int clampIdx(int v) {
        return v < 0 ? 0 : (v > 2 ? 2 : v);
    }

    private static int[] parseHm(String t) {
        try {
            String[] p = t.split(":");
            return new int[]{Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim())};
        } catch (Exception e) {
            return null;
        }
    }

    public static String fmt12(String hhmm) {
        if (hhmm == null) return "";
        int[] hm = parseHm(hhmm);
        if (hm == null) return "";
        int h = hm[0];
        String ampm = h >= 12 ? "PM" : "AM";
        h = h % 12;
        if (h == 0) h = 12;
        return String.format(Locale.US, "%02d:%02d %s", h, hm[1], ampm);
    }

    // ------------------------------------------------------------------ time helpers

    private static long todayAt(int h, int m) {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, h);
        c.set(Calendar.MINUTE, m);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private static long startOfTomorrow() {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_YEAR, 1);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    /** next time (strictly after now) that falls on weekday dow0 (0=Sun..6=Sat) at h:m */
    private static long nextWeekly(int dow0, int h, int m, long now) {
        Calendar base = Calendar.getInstance();
        base.setTimeInMillis(now);
        for (int i = 0; i < 8; i++) {
            Calendar t = (Calendar) base.clone();
            t.add(Calendar.DAY_OF_YEAR, i);
            t.set(Calendar.HOUR_OF_DAY, h);
            t.set(Calendar.MINUTE, m);
            t.set(Calendar.SECOND, 0);
            t.set(Calendar.MILLISECOND, 0);
            if (t.get(Calendar.DAY_OF_WEEK) - 1 == dow0 && t.getTimeInMillis() > now) {
                return t.getTimeInMillis();
            }
        }
        return -1;
    }

    private static long nextDaily(int h, int m, long now) {
        long t = todayAt(h, m);
        if (t > now) return t;
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(t);
        c.add(Calendar.DAY_OF_YEAR, 1);
        return c.getTimeInMillis();
    }

    // ------------------------------------------------------------------ PendingIntent plumbing

    private static Intent eventIntent(Context app, String key) {
        Intent i = new Intent(app, RoutineAlarmReceiver.class);
        i.setAction(RoutineAlarmReceiver.ACTION_FIRE);
        i.setData(Uri.parse("dailyroutine://event/" + Uri.encode(key)));
        return i;
    }

    private static void cancelKey(Context app, AlarmManager am, String key) {
        try {
            PendingIntent pi = PendingIntent.getBroadcast(app, key.hashCode(), eventIntent(app, key),
                    PendingIntent.FLAG_NO_CREATE | immutableFlag());
            if (pi != null) {
                am.cancel(pi);
                pi.cancel();
            }
        } catch (Exception ignored) {}
    }

    private static void scheduleOne(Context app, AlarmManager am, String key, long when, boolean alarmClock,
                                    String type, String taskId, String title, String body, String hhmm) {
        Intent i = eventIntent(app, key);
        i.putExtra("type", type);
        i.putExtra("key", key);
        i.putExtra("taskId", taskId == null ? "" : taskId);
        i.putExtra("title", title == null ? "" : title);
        i.putExtra("body", body == null ? "" : body);
        i.putExtra("time", hhmm == null ? "" : hhmm);

        PendingIntent pi = PendingIntent.getBroadcast(app, key.hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | immutableFlag());
        try {
            if (alarmClock) {
                Intent show = new Intent(app, MainActivity.class);
                show.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                PendingIntent showPi = PendingIntent.getActivity(app, 7, show,
                        PendingIntent.FLAG_UPDATE_CURRENT | immutableFlag());
                am.setAlarmClock(new AlarmManager.AlarmClockInfo(when, showPi), pi);
            } else if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
            } else if (Build.VERSION.SDK_INT >= 23) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, when, pi);
            }
        } catch (SecurityException se) {
            try {
                if (Build.VERSION.SDK_INT >= 23) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, when, pi);
                }
            } catch (Exception ignored) {}
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------------ snooze

    public static void addSnooze(Context ctx, String taskId, String title, String body, String hhmm, int minutes) {
        SharedPreferences sp = prefs(ctx);
        JSONArray arr;
        try {
            arr = new JSONArray(sp.getString(KEY_SNOOZES, "[]"));
        } catch (Exception e) {
            arr = new JSONArray();
        }
        try {
            long when = System.currentTimeMillis() + minutes * 60000L;
            JSONObject o = new JSONObject();
            o.put("key", "z" + when);
            o.put("when", when);
            o.put("taskId", taskId == null ? "" : taskId);
            o.put("title", title == null ? "" : title);
            o.put("body", body == null ? "" : body);
            o.put("time", hhmm == null ? "" : hhmm);
            arr.put(o);
        } catch (Exception ignored) {}
        sp.edit().putString(KEY_SNOOZES, arr.toString()).apply();
        scheduleAll(ctx);
    }

    // ------------------------------------------------------------------ main entry

    /** Cancel everything we scheduled before and program the next occurrences again. */
    public static synchronized void scheduleAll(Context ctx) {
        Context app = ctx.getApplicationContext();
        ensureChannels(app);
        AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;

        SharedPreferences sp = prefs(app);
        Set<String> oldKeys = new HashSet<String>(sp.getStringSet(KEY_ACTIVE, new HashSet<String>()));
        for (String k : oldKeys) cancelKey(app, am, k);

        Set<String> newKeys = new HashSet<String>();
        long now = System.currentTimeMillis();
        JSONObject data = data(app);
        JSONObject routines = data.optJSONObject("routines");
        if (routines == null) routines = new JSONObject();

        int today = Calendar.getInstance().get(Calendar.DAY_OF_WEEK) - 1;
        long interval = Math.max(1, data.optInt("nagInterval", 5)) * 60000L;
        long endOfDay = startOfTomorrow();

        // 1) routine task alarms (weekly per weekday) + 2) nag reminders (today only)
        for (int d = 0; d < 7; d++) {
            JSONArray tasks = routines.optJSONArray(String.valueOf(d));
            if (tasks == null) continue;
            for (int i = 0; i < tasks.length(); i++) {
                JSONObject t = tasks.optJSONObject(i);
                if (t == null) continue;
                String id = t.optString("id", "");
                String time = t.optString("time", "");
                int[] hm = parseHm(time);
                if (id.isEmpty() || hm == null) continue;
                String title = t.optString("title", "Daily Routine");
                String desc = t.optString("desc", "");

                if (t.optBoolean("alarm", false)) {
                    long when = nextWeekly(d, hm[0], hm[1], now);
                    if (when > 0 && when <= now + WINDOW_MS) {
                        String key = "task_" + d + "_" + id;
                        scheduleOne(app, am, key, when, true, "task", id, title, desc, time);
                        newKeys.add(key);
                    }
                }

                if (d == today && t.optBoolean("nag", false) && !isDoneToday(app, id)) {
                    long due = todayAt(hm[0], hm[1]);
                    long first = t.optBoolean("alarm", false) ? due + interval : due + 60000L;
                    long ref = now + 1000L;
                    long next;
                    if (ref <= first) {
                        next = first;
                    } else {
                        long k = (ref - first + interval - 1) / interval;
                        next = first + k * interval;
                    }
                    if (next < endOfDay) {
                        String key = "nag_" + id;
                        scheduleOne(app, am, key, next, false, "nag", id, title, desc, time);
                        newKeys.add(key);
                    }
                }
            }
        }

        // 3) standalone alarms (every day)
        JSONArray sas = data.optJSONArray("standalone");
        if (sas != null) {
            for (int i = 0; i < sas.length(); i++) {
                JSONObject s = sas.optJSONObject(i);
                if (s == null || !s.optBoolean("enabled", false)) continue;
                String time = s.optString("time", "");
                int[] hm = parseHm(time);
                if (hm == null) continue;
                String sid = s.optString("id", "sa" + i);
                long when = nextDaily(hm[0], hm[1], now);
                String key = "sa_" + sid;
                scheduleOne(app, am, key, when, true, "sa", "", s.optString("label", "Daily Routine"), "", time);
                newKeys.add(key);
            }
        }

        // 4) snoozes (persisted so they survive reboot)
        try {
            JSONArray sn = new JSONArray(sp.getString(KEY_SNOOZES, "[]"));
            JSONArray keep = new JSONArray();
            for (int i = 0; i < sn.length(); i++) {
                JSONObject o = sn.optJSONObject(i);
                if (o == null) continue;
                long when = o.optLong("when", 0L);
                if (when <= now) continue;
                String key = "snooze_" + o.optString("key", "z" + when);
                scheduleOne(app, am, key, when, true, "snooze", o.optString("taskId", ""),
                        o.optString("title", "Daily Routine"), o.optString("body", ""), o.optString("time", ""));
                newKeys.add(key);
                keep.put(o);
            }
            sp.edit().putString(KEY_SNOOZES, keep.toString()).apply();
        } catch (Exception ignored) {}

        // 5) midnight refresh (so nag chain for the new day starts even if app is closed)
        Calendar mid = Calendar.getInstance();
        mid.setTimeInMillis(endOfDay + 10000L);
        scheduleOne(app, am, "midnight", mid.getTimeInMillis(), false, "midnight", "", "", "", "");
        newKeys.add("midnight");

        sp.edit().putStringSet(KEY_ACTIVE, newKeys).apply();
    }
                }
