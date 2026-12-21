package ru.sitewatch.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.net.Network;
import android.os.Build;
import java.util.concurrent.Future;

/** Delivery can use any internet connection, independently of the measurement schedule. */
public final class UploadJob extends JobService {
    private static final int ID = 1703;
    private JobParameters current;
    private Future<?> task;

    private static JobInfo.Builder job(Context c) {
        return new JobInfo.Builder(ID, new ComponentName(c, UploadJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true);
    }

    static synchronized void schedule(Context c) {
        JobScheduler scheduler = c.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(ID) != null) return;
        JobInfo job = job(c)
                .setMinimumLatency(30_000)
                .setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build();
        scheduler.schedule(job);
    }

    static synchronized void retrySoon(Context c) {
        // Only spend expedited quota when the in-check delivery left work behind.
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                JobScheduler scheduler = c.getSystemService(JobScheduler.class);
                JobInfo current = scheduler.getPendingJob(ID);
                if (current != null && current.isExpedited()) return;
                if (scheduler.schedule(job(c).setExpedited(true).build()) == JobScheduler.RESULT_SUCCESS) return;
            } catch (IllegalArgumentException | IllegalStateException | SecurityException ignored) {
                // Fall back to the persisted regular job on restricted devices.
            }
        }
        schedule(c);
    }

    @Override public boolean onStartJob(JobParameters params) {
        current = params;
        Network assigned = Build.VERSION.SDK_INT >= 28 ? params.getNetwork() : null;
        task = Sync.send(this, assigned, () -> {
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
