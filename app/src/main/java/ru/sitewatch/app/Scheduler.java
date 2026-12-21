package ru.sitewatch.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PersistableBundle;
import java.time.ZoneId;

/** A user-scheduled alarm, with a persistent job as a fallback for the same slot. */
final class Scheduler {
    private static final int A = 1701, B = 1702;
    private static final String DUE = "due";
    static final String WAKE = "ru.sitewatch.app.CHECK_DUE";

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("schedule", Context.MODE_PRIVATE);
    }

    static Plan read(Context c) {
        SharedPreferences p = prefs(c);
        Plan plan = new Plan();
        plan.days = p.getInt("days", plan.days);
        plan.enabled = p.getBoolean("enabled", plan.enabled);
        plan.shots = p.getBoolean("shots", plan.shots);
        for (int d = 0; d < 7; d++) {
            plan.restore(d, p.getString("times" + d, null), p.getInt("m" + d, 600));
        }
        return plan;
    }

    static boolean save(Context c, Plan plan) {
        if (plan.days == 0) return false;
        Plan old = read(c);
        boolean changed = old.days != plan.days || old.enabled != plan.enabled;
        SharedPreferences.Editor e = prefs(c).edit().putInt("days", plan.days)
                .putBoolean("enabled", plan.enabled).putBoolean("shots", plan.shots);
        for (int d = 0; d < 7; d++) {
            String times = plan.encode(d);
            if (plan.selected(d) && !times.equals(old.encode(d))) changed = true;
            e.putString("times" + d, times);
        }
        e.apply();
        return sync(c, changed);
    }

    static long due(Context c) { return prefs(c).getLong(DUE, 0); }

    static boolean matches(Context c, int id, long planned) {
        return planned > 0 && due(c) == planned && prefs(c).getInt("id", 0) == id && read(c).enabled;
    }

    static boolean exactAllowed(Context c) {
        if (Build.VERSION.SDK_INT < 31) return true;
        try {
            AlarmManager alarms = c.getSystemService(AlarmManager.class);
            return alarms != null && alarms.canScheduleExactAlarms();
        } catch (SecurityException | IllegalStateException unavailable) {
            return false;
        }
    }

    private static PendingIntent signal(Context c, long due, boolean exact) {
        Intent intent = new Intent(c, ClockReceiver.class).setAction(WAKE)
                .putExtra(DUE, due).putExtra("exact", exact);
        return PendingIntent.getBroadcast(c, 0, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static void setWakeup(Context c, long due) {
        AlarmManager alarms = c.getSystemService(AlarmManager.class);
        if (due > 0) {
            try {
                if (exactAllowed(c)) {
                    alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, signal(c, due, true));
                    return;
                }
            } catch (SecurityException | IllegalStateException ignored) {
                // Access can be revoked while the plan is being installed.
                CheckTrace.event(c, "Точный сигнал отклонён системой");
            }
        }
        try {
            if (due == 0) alarms.cancel(signal(c, 0, false));
            else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, signal(c, due, false));
        } catch (SecurityException | IllegalStateException ignored) {
            CheckTrace.event(c, "Сигнал недоступен. Осталась резервная задача");
        }
    }

    static void wake(Context c, Intent signal) {
        int id = prefs(c).getInt("id", 0);
        long due = signal.getLongExtra(DUE, 0);
        if (!matches(c, id, due) || due > System.currentTimeMillis()) return;
        boolean exact = signal.getBooleanExtra("exact", false);
        CheckTrace.event(c, (exact ? "Точный сигнал" : "Неточный сигнал") + " по плану " + CheckTrace.time(due));
        if (CheckJob.running() || AlarmCheckService.runningFor(due)) return;
        // Android 12+ permits this background start only for an exact alarm
        // requested by the user. An inexact alarm stays on the job path.
        if ((exact || Build.VERSION.SDK_INT < 31) && AlarmCheckService.request(c, id, due)) return;
        accelerate(c, id, due);
    }

    static void accelerate(Context c, int id, long due) {
        if (!matches(c, id, due) || CheckJob.running()) return;
        JobScheduler js = c.getSystemService(JobScheduler.class);
        // Android may already be binding the original job as the signal arrives.
        // A separate ID keeps its delayed stop callback away from the new run.
        int nextId = id == A ? B : A;
        try {
            JobInfo.Builder job = baseJob(c, nextId, due, true);
            // A network constraint lets expedited jobs use data during Doze.
            // The original job keeps an offline deadline until this one starts.
            if (Build.VERSION.SDK_INT >= 31) job.setExpedited(true);
            if (js.schedule(job.build()) != JobScheduler.RESULT_SUCCESS)
                CheckTrace.event(c, "Ожидаем резервную задачу Android");
        } catch (IllegalArgumentException | IllegalStateException | SecurityException ignored) {
            // If quota is exhausted or acceleration unavailable, keep the original job.
        }
    }

    static boolean claim(Context c, int id, long planned, boolean fast) {
        if (matches(c, id, planned)) return true;
        int original = id == A ? B : A;
        if (!fast || CheckJob.running() || !matches(c, original, planned)) return false;
        prefs(c).edit().putInt("id", id).apply();
        c.getSystemService(JobScheduler.class).cancel(original);
        return true;
    }

    // All changes to the system scheduler occur on the main thread.
    static boolean sync(Context c, boolean resetClock) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        Plan plan = read(c);
        Sync.config(c);
        if (!plan.enabled || !Store.get(c).hasSites()) {
            prefs(c).edit().remove(DUE).remove("id").apply();
            js.cancel(A);
            js.cancel(B);
            setWakeup(c, 0);
            return true;
        }
        int id = prefs(c).getInt("id", A);
        long now = System.currentTimeMillis();
        long target = due(c);
        if (target == 0 || resetClock) target = plan.next(now, ZoneId.systemDefault());
        JobInfo existing = js.getPendingJob(id);
        if (!resetClock && existing != null && existing.getExtras().getLong(DUE) == target
                && existing.getExtras().getBoolean("mobileOnly")
                && (target <= now || existing.getExtras().getBoolean("alarmFirst") == exactAllowed(c))) {
            if (target > now) setWakeup(c, target);
            return true;
        }
        boolean success = put(c, js, id, target);
        if (success) js.cancel(id == A ? B : A);
        return success;
    }

    static boolean finish(Context c, int id, long previous) {
        if (!matches(c, id, previous)) return true;
        // Never replace a running job under the same ID. Its completion would cancel the new run.
        long next = read(c).next(Math.max(System.currentTimeMillis(), previous), ZoneId.systemDefault());
        return put(c, c.getSystemService(JobScheduler.class), id == A ? B : A, next);
    }

    static void finishAlarm(Context c, int id, long previous, boolean watched) {
        if (!matches(c, id, previous)) return;
        if (!finish(c, id, previous)) {
            CheckTrace.event(c, "Не удалось назначить следующий запуск. Осталась резервная задача");
        } else if (!watched) {
            // Cancel only the completed slot. An observing job finishes via its own callback.
            c.getSystemService(JobScheduler.class).cancel(id);
        }
    }

    private static JobInfo.Builder baseJob(Context c, int id, long due, boolean fast) {
        PersistableBundle extras = new PersistableBundle();
        extras.putLong(DUE, due);
        // Runner explicitly requests cellular, independent of the default network.
        extras.putBoolean("mobileOnly", true);
        extras.putBoolean("alarmFirst", !fast && exactAllowed(c));
        extras.putBoolean("fast", fast);
        return new JobInfo.Builder(id, new ComponentName(c, CheckJob.class))
                .setExtras(extras)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL);
    }

    private static boolean put(Context c, JobScheduler js, int id, long due) {
        long delay = Math.max(0, due - System.currentTimeMillis());
        JobInfo.Builder builder = baseJob(c, id, due, false);
        // The deadline lets the app report a missed mobile test even if completely offline.
        // Give the alarm a head start. Keep a second trigger even if the
        // vendor drops the alarm or the system revokes exact-alarm access.
        long fallback = delay > 0 && exactAllowed(c) ? 45_000L : 0L;
        JobInfo job = builder.setMinimumLatency(delay + fallback).setOverrideDeadline(delay + 90_000).build();
        try {
            if (js.schedule(job) != JobScheduler.RESULT_SUCCESS) return false;
        } catch (IllegalStateException | SecurityException ex) { return false; }
        prefs(c).edit().putLong(DUE, due).putInt("id", id).apply();
        setWakeup(c, delay > 0 ? due : 0);
        CheckTrace.event(c, "Задание назначено на " + CheckTrace.time(due));
        return true;
    }

    static boolean retryAfterDisconnect(Context c, int id, long planned) {
        return matches(c, id, planned)
                && put(c, c.getSystemService(JobScheduler.class), id == A ? B : A, planned);
    }
}
