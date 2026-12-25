package local.cindercat.reader.update;

import android.annotation.TargetApi;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

public final class AutoUpdateJob extends JobService {
    static final String INSTALL_CODE = "cinderliber_version_code";
    static final String MANUAL_CODE = "approval_required_for";
    private static final int JOB_ID = 20103;
    private static final Object INSTALL_GATE = new Object();
    private static final ReentrantLock TRANSFER = new ReentrantLock();
    private static boolean foreground;
    private Run active;

    private record Run(JobParameters params, AtomicBoolean stopped) {}

    static boolean supported(Context context) {
        return Build.VERSION.SDK_INT >= 31 && UpdateFeed.PACKAGE.equals(context.getPackageName());
    }

    @SuppressWarnings("deprecation")
    static boolean direct(Context context) {
        if (!UpdateFeed.PACKAGE.equals(context.getPackageName())) return false;
        String installer = context.getPackageManager().getInstallerPackageName(context.getPackageName());
        return installer == null || installer.equals(context.getPackageName())
                || installer.endsWith(".packageinstaller") || installer.equals("com.android.shell")
                || installer.equals("com.android.chrome") || installer.equals("com.android.providers.downloads")
                || installer.equals("com.google.android.documentsui") || installer.equals("com.android.documentsui")
                || installer.equals("com.sec.android.app.myfiles") || installer.equals("com.google.android.apps.nbu.files");
    }

    static boolean enabled(Context context) {
        return direct(context) && UpdateClient.preferences(context).getBoolean("automatic", false);
    }

    static boolean setEnabled(Context context, boolean enable) {
        synchronized (INSTALL_GATE) {
            if (enable && !direct(context)) return false;
            JobScheduler scheduler = context.getSystemService(JobScheduler.class);
            if (scheduler == null) return false;
            var preferences = UpdateClient.preferences(context);
            if (!enable) {
                if (!preferences.edit().putBoolean("automatic", false).commit()) return false;
                scheduler.cancel(JOB_ID);
                return true;
            }
            if (!preferences.edit().putBoolean("automatic", true).commit()) return false;
            if (!supported(context) || scheduler.getPendingJob(JOB_ID) != null) return true;
            JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(context, AutoUpdateJob.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setPeriodic(TimeUnit.HOURS.toMillis(12))
                    .setRequiresDeviceIdle(true)
                    .setPersisted(true)
                    .build();
            if (scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS) return true;
            preferences.edit().putBoolean("automatic", false).apply();
            return false;
        }
    }

    static void rescheduleIfEnabled(Context context) {
        if (!enabled(context) || !supported(context)) return;
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler != null && scheduler.getPendingJob(JOB_ID) == null) setEnabled(context, true);
    }

    private boolean onUnmeteredConnection() {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        if (manager == null) return false;
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(manager.getActiveNetwork());
        return capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }

    public static void foreground(boolean visible) {
        synchronized (INSTALL_GATE) {
            foreground = visible;
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        if (!supported(this) || !enabled(this) || !getPackageManager().canRequestPackageInstalls() || !onUnmeteredConnection()) return false;
        Run run = new Run(params, new AtomicBoolean());
        active = run;
        new Thread(() -> {
            boolean retry = update(run.stopped());
            new Handler(Looper.getMainLooper()).post(() -> {
                if (active != run) return;
                active = null;
                jobFinished(run.params(), retry);
            });
        }, "cinderliber-auto-update").start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (active != null && active.params().getJobId() == params.getJobId()) {
            active.stopped().set(true);
            active = null;
        }
        return enabled(this);
    }

    private boolean update(AtomicBoolean stopped) {
        if (!TRANSFER.tryLock()) return true;
        File apk = null;
        try {
            synchronized (INSTALL_GATE) {
                if (foreground || stopped.get()) return true;
            }
            UpdateFeed.Release release = UpdateClient.check(this);
            if (release == null || stopped.get()
                    || UpdateClient.preferences(this).getInt(MANUAL_CODE, 0) == release.code()) return false;
            apk = UpdateClient.download(this, release, stopped);
            if (Build.VERSION.SDK_INT >= 31) return stageInstall(release, apk, stopped);
            return false;
        } catch (Exception error) {
            // A later scheduled check can retry without interrupting use of the app.
            return false;
        } finally {
            if (apk != null) apk.delete();
            TRANSFER.unlock();
        }
    }

    @TargetApi(31)
    private boolean stageInstall(UpdateFeed.Release release, File apk, AtomicBoolean stopped) throws Exception {
        PackageInstaller installer = getPackageManager().getPackageInstaller();
        for (PackageInstaller.SessionInfo existing : installer.getMySessions()) {
            if (UpdateFeed.PACKAGE.equals(existing.getAppPackageName())) return false;
        }
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(UpdateFeed.PACKAGE);
        params.setSize(release.bytes());
        params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = installer.createSession(params);
        boolean committed = false;
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (FileInputStream input = new FileInputStream(apk);
                 OutputStream out = session.openWrite("base.apk", 0, release.bytes())) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                while (!stopped.get() && (count = input.read(buffer)) != -1) out.write(buffer, 0, count);
                session.fsync(out);
            }
            synchronized (INSTALL_GATE) {
                if (foreground || stopped.get() || !enabled(this) || !onUnmeteredConnection()
                        || !getPackageManager().canRequestPackageInstalls()) {
                    return true;
                }
                Intent callback = new Intent(this, UpdateInstallReceiver.class).putExtra(INSTALL_CODE, release.code());
                PendingIntent result = PendingIntent.getBroadcast(this, id, callback,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                session.commit(result.getIntentSender());
                committed = true;
                return false;
            }
        } finally {
            if (!committed) installer.abandonSession(id);
        }
    }
}
