package local.cindercat.reader;

import android.app.job.*;
import android.content.*;

public final class SyncJob extends JobService {
    private static final int PERIODIC = 28310;
    private static final int PENDING = 28311;

    static void periodic(Context context) {
        var component = new ComponentName(context, SyncJob.class);
        context.getSystemService(JobScheduler.class).schedule(new JobInfo.Builder(PERIODIC, component)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(15 * 60 * 1000L).setPersisted(true).build());
        pending(context);
    }

    static void pending(Context context) {
        JobScheduler jobs = context.getSystemService(JobScheduler.class);
        if (jobs.getPendingJob(PENDING) != null) return;
        jobs.schedule(new JobInfo.Builder(PENDING, new ComponentName(context, SyncJob.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setMinimumLatency(12_000).setPersisted(true).build());
    }

    static void cancel(Context context) {
        var scheduler = context.getSystemService(JobScheduler.class);
        scheduler.cancel(PERIODIC);
        scheduler.cancel(PENDING);
    }

    @Override public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            boolean retry = false;
            try { new DavSync(this).sync(); }
            catch (Exception error) { retry = params.getJobId() == PENDING; }
            if (!Thread.currentThread().isInterrupted()) jobFinished(params, retry);
        }, "reader-sync").start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) { return true; }
}
