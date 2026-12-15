package ru.sitewatch.app;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.PersistableBundle;
import java.time.ZoneId;

/** A persisted one-off job, calculated in local time. No polling and no exact alarm. */
final class Scheduler {
    private static final int A = 1701, B = 1702;
    private static final String DUE = "due";

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("schedule", Context.MODE_PRIVATE);
    }

    static Plan read(Context c) {
        SharedPreferences p = prefs(c);
        Plan plan = new Plan();
        plan.days = p.getInt("days", plan.days);
        plan.enabled = p.getBoolean("enabled", plan.enabled);
        plan.shots = p.getBoolean("shots", plan.shots);
        for (int d = 0; d < 7; d++) plan.minutes[d] = p.getInt("m" + d, plan.minutes[d]);
        return plan;
    }

    static boolean save(Context c, Plan plan) {
        if (plan.days == 0) return false;
        Plan old = read(c);
        boolean changed = old.days != plan.days || old.enabled != plan.enabled;
        SharedPreferences.Editor e = prefs(c).edit().putInt("days", plan.days)
                .putBoolean("enabled", plan.enabled).putBoolean("shots", plan.shots);
        for (int d = 0; d < 7; d++) {
            if (plan.selected(d) && plan.minutes[d] != old.minutes[d]) changed = true;
            e.putInt("m" + d, plan.minutes[d]);
        }
        e.apply();
        return sync(c, changed);
    }

    static long due(Context c) { return prefs(c).getLong(DUE, 0); }

    static boolean matches(Context c, int id, long planned) {
        return planned > 0 && due(c) == planned && prefs(c).getInt("id", 0) == id && read(c).enabled;
    }

    // All changes to the system scheduler occur on the main thread.
    static boolean sync(Context c, boolean resetClock) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        Plan plan = read(c);
        if (!plan.enabled || !Store.get(c).hasSites()) {
            prefs(c).edit().remove(DUE).remove("id").apply();
            js.cancel(A);
            js.cancel(B);
            return true;
        }
        int id = prefs(c).getInt("id", A);
        long now = System.currentTimeMillis();
        long target = due(c);
        if (target == 0 || resetClock) target = plan.next(now, ZoneId.systemDefault());
        JobInfo existing = js.getPendingJob(id);
        if (!resetClock && existing != null && existing.getExtras().getLong(DUE) == target) return true;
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

    private static boolean put(Context c, JobScheduler js, int id, long due) {
        PersistableBundle extras = new PersistableBundle();
        extras.putLong(DUE, due);
        JobInfo job = new JobInfo.Builder(id, new ComponentName(c, CheckJob.class))
                .setExtras(extras)
                .setMinimumLatency(Math.max(0, due - System.currentTimeMillis()))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build();
        try {
            if (js.schedule(job) != JobScheduler.RESULT_SUCCESS) return false;
        } catch (IllegalStateException | SecurityException ex) { return false; }
        prefs(c).edit().putLong(DUE, due).putInt("id", id).apply();
        return true;
    }
}
