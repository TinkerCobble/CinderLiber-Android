package local.cindercat.reader;

import android.app.job.*;
import android.content.*;

public final class SyncJob extends JobService {
    private static final int PERIODIC = 28310;
    private static final int PENDING = 28311;

    static void cancel(Context context) {
        var scheduler = context.getSystemService(JobScheduler.class);
        scheduler.cancel(PERIODIC);
        scheduler.cancel(PENDING);
    }

    // Persisted jobs from earlier installations can fire before the first launch.
    @Override public boolean onStartJob(JobParameters params) {
        getSystemService(JobScheduler.class).cancel(params.getJobId());
        return false;
    }

    @Override public boolean onStopJob(JobParameters params) { return false; }
}
