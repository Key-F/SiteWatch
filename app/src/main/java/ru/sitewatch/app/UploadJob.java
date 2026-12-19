package ru.sitewatch.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import java.util.concurrent.Future;

/** Delivery can use any internet connection, independently of the measurement schedule. */
public final class UploadJob extends JobService {
    private static final int ID = 1703;
    private JobParameters current;
    private Future<?> task;

    static synchronized void schedule(Context c) {
        JobScheduler scheduler = c.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(ID) != null) return;
        JobInfo job = new JobInfo.Builder(ID, new ComponentName(c, UploadJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(30_000)
                .setPersisted(true)
                .setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build();
        scheduler.schedule(job);
    }

    @Override public boolean onStartJob(JobParameters params) {
        current = params;
        task = Sync.send(this, () -> {
            if (current != params) return;
            current = null;
            task = null;
            boolean retry;
            try { retry = Sync.pending(this); }
            catch (RuntimeException unavailable) { retry = true; }
            jobFinished(params, retry);
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (current == null || current.getJobId() != params.getJobId()) return false;
        current = null;
        if (task != null) task.cancel(true);
        task = null;
        return true;
    }
}
