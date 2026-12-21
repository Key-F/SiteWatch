package ru.sitewatch.app;

import android.app.job.JobParameters;
import android.app.job.JobService;
import java.util.concurrent.Future;

public final class CheckJob extends JobService {
    private JobParameters current;
    private Future<?> task;
    private static boolean active;

    static boolean running() { return active; }

    @Override public boolean onStartJob(JobParameters params) {
        long planned = params.getExtras().getLong("due");
        int id = params.getJobId();
        boolean fast = params.getExtras().getBoolean("fast");
        if (!Scheduler.claim(this, id, planned, fast)) return false;
        if (planned > System.currentTimeMillis()) {
            Scheduler.sync(this, true);
            return false;
        }
        current = params;
        if (AlarmCheckService.observe(planned, () -> {
            if (current != params) return;
            current = null;
            jobFinished(params, Scheduler.matches(this, id, planned));
        })) return true;
        active = true;
        CheckTrace.event(this, "Проверка запущена планировщиком по плану " + CheckTrace.time(planned));
        task = Runner.start(this, planned, android.os.Build.VERSION.SDK_INT >= 28 ? params.getNetwork() : null, success -> {
            if (current != params) return;
            current = null;
            active = false;
            task = null;
            boolean retry = !success || !Scheduler.finish(this, id, planned);
            jobFinished(params, retry);
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (current != null && current.getJobId() == params.getJobId()) {
            current = null;
            active = false;
            if (task == null) return Scheduler.matches(this, params.getJobId(), params.getExtras().getLong("due"));
            CheckTrace.event(this, "Android прервал фоновую задачу");
            task.cancel(true);
            task = null;
            if (android.os.Build.VERSION.SDK_INT >= 31
                    && params.getStopReason() == JobParameters.STOP_REASON_CONSTRAINT_CONNECTIVITY
                    && Scheduler.retryAfterDisconnect(this, params.getJobId(), params.getExtras().getLong("due"))) {
                return false;
            }
        }
        return Scheduler.matches(this, params.getJobId(), params.getExtras().getLong("due"));
    }
}
