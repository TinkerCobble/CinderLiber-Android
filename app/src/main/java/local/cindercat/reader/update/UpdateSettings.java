package local.cindercat.reader.update;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.widget.Toast;

import local.cindercat.reader.BuildConfig;

import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;

public final class UpdateSettings {
    private final Activity activity;
    private final Runnable refresh;
    private boolean busy;
    private boolean resumed;
    private UpdateFeed.Release pending;

    public void onPause() {
        resumed = false;
    }

    public UpdateSettings(Activity activity, Runnable refresh) {
        this.activity = activity;
        this.refresh = refresh;
    }

    public String summary() {
        if (!AutoUpdateJob.direct(activity)) return "Updates are managed by your installer.";
        if (AutoUpdateJob.enabled(activity)) {
            if (!AutoUpdateJob.supported(activity)) return "Automatic checks on. Android asks before installing.";
            if (!canInstall()) return "Allow installs from CinderLiber to finish setup.";
            if (needsApproval()) return "Android requires approval for an available update.";
            return "Automatic updates on when the device is idle and on an unmetered network.";
        }
        return "Automatic updates off. Check or change update settings.";
    }

    public void open() {
        if (!AutoUpdateJob.direct(activity)) {
            toast("Check for updates in the store that installed this app.");
            return;
        }
        boolean background = AutoUpdateJob.supported(activity);
        boolean automatic = AutoUpdateJob.enabled(activity);
        String note = needsApproval()
                ? "\n\nAndroid requires approval for an available update. Use Check now to install it." : "";
        String options = !background ? "Check for signed releases from CinderCat Apps when you open CinderLiber. Android requires your approval to install each update." : "CinderLiber checks for signed updates from CinderCat Apps. Automatic installs wait "
                + "for an idle device and an unmetered connection. Android may ask for approval." + note;
        new AlertDialog.Builder(activity).setTitle("App updates").setMessage(options)
                .setPositiveButton("Check now", (dialog, which) -> check())
                .setNeutralButton(automatic ? "Turn off auto-update" : "Turn on auto-update", (dialog, which) -> {
                    if (AutoUpdateJob.setEnabled(activity, !automatic)) {
                        refresh.run();
                        if (background && !automatic && !canInstall()) askPermission();
                        else toast(automatic ? "Automatic updates off" : "Automatic updates on");
                    } else toast("Automatic update settings could not be saved");
                })
                .setNegativeButton(background && automatic && !canInstall() ? "Allow installs" : "Close", (dialog, which) -> {
                    if (background && automatic && !canInstall()) askPermission();
                }).show();
    }

    private boolean needsApproval() {
        return UpdateClient.preferences(activity).getInt(AutoUpdateJob.MANUAL_CODE, 0) > BuildConfig.VERSION_CODE;
    }

    private boolean canInstall() {
        return activity.getPackageManager().canRequestPackageInstalls();
    }

    /** Check at most once per six hours without interrupting an active download or a book. */
    public void onResume() {
        resumed = true;
        if (!AutoUpdateJob.direct(activity)) return;
        var settings = UpdateClient.preferences(activity);
        if (!settings.contains("automatic") && !settings.contains("asked_for_updates")) {
            settings.edit().putBoolean("asked_for_updates", true).apply();
            boolean background = AutoUpdateJob.supported(activity);
            String how = background
                    ? "Allow installs from CinderLiber in Android settings to update when the app is closed and the device is idle on an unmetered connection. Android may ask for approval."
                    : "When an update is ready, Android will ask you to confirm each installation.";
            new AlertDialog.Builder(activity).setTitle("Turn on automatic updates?")
                    .setMessage("Check CinderCat Apps for signed releases when you open CinderLiber. " + how)
                    .setNegativeButton("Later", null)
                    .setPositiveButton("Turn on", (dialog, which) -> {
                        if (!AutoUpdateJob.setEnabled(activity, true)) {
                            toast("Could not schedule updates. Try again in App updates.");
                            return;
                        }
                        if (background && !canInstall()) askPermission();
                        else check();
                    }).show();
            return;
        }
        if (pending != null && canInstall()) {
            UpdateFeed.Release release = pending;
            pending = null;
            offer(release);
            return;
        }
        if (busy || !AutoUpdateJob.enabled(activity)) return;
        AutoUpdateJob.rescheduleIfEnabled(activity);
        var prefs = UpdateClient.preferences(activity);
        long now = System.currentTimeMillis();
        long last = prefs.getLong("last_check", 0);
        if (now >= last && now - last < 6 * 60 * 60 * 1000L) return;
        busy = true;
        new Thread(() -> {
            try {
                UpdateFeed.Release release = UpdateClient.check(activity.getApplicationContext());
                prefs.edit().putLong("last_check", System.currentTimeMillis()).apply();
                onResult(() -> {
                    if (release == null || !AutoUpdateJob.enabled(activity) || !resumed) return;
                    if (AutoUpdateJob.supported(activity) && canInstall() && !needsApproval()) return;
                    offer(release);
                });
            } catch (Exception unavailable) {
                onResult(() -> { }); // Offline reading still works. Retry on a later launch.
            }
        }, "catalog-check").start();
    }

    private void check() {
        if (busy) return;
        busy = true;
        toast("Checking for updatesâ€¦");
        new Thread(() -> {
            try {
                UpdateFeed.Release release = UpdateClient.check(activity.getApplicationContext());
                onResult(() -> {
                    if (release == null) {
                        toast("CinderLiber is up to date");
                        return;
                    }
                    offer(release);
                });
            } catch (Exception error) {
                onResult(() -> toast("Could not verify updates. Try again when connected."));
            }
        }, "cinderliber-update-check").start();
    }

    private void offer(UpdateFeed.Release release) {
        new AlertDialog.Builder(activity).setTitle("CinderLiber " + release.version())
                .setMessage(release.notes() + "\n\nDownload the verified update and open the Android installer? Your books stay in CinderLiber.")
                .setPositiveButton("Download update", (dialog, which) -> {
                    if (canInstall()) download(release);
                    else {
                        pending = release;
                        askPermission();
                    }
                })
                .setNegativeButton("Later", null).show();
    }

    private void download(UpdateFeed.Release release) {
        if (busy) return;
        busy = true;
        toast("Downloading and verifyingâ€¦");
        new Thread(() -> {
            try {
                File apk = UpdateClient.download(activity.getApplicationContext(), release, new AtomicBoolean());
                onResult(() -> {
                    Uri uri = VerifiedApkProvider.uri(activity.getPackageName() + ".verified-update", apk);
                    Intent install = new Intent(Intent.ACTION_INSTALL_PACKAGE, uri);
                    install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try {
                        activity.startActivity(install);
                    } catch (ActivityNotFoundException | SecurityException error) {
                        apk.delete();
                        toast("Android could not open the package installer.");
                    }
                });
            } catch (Exception error) {
                onResult(() -> toast("The download could not be verified."));
            }
        }, "cinderliber-update-download").start();
    }

    private void onResult(Runnable display) {
        activity.runOnUiThread(() -> {
            busy = false;
            if (!activity.isFinishing() && !activity.isDestroyed()) display.run();
        });
    }

    private void askPermission() {
        new AlertDialog.Builder(activity).setTitle("Allow CinderLiber updates")
                .setMessage("In Android settings, allow installs from this source. Then return to CinderLiber.")
                .setPositiveButton("Open Android settings", (dialog, which) -> {
                    try {
                        activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + activity.getPackageName())));
                    } catch (ActivityNotFoundException error) {
                        toast("Open Android's Install unknown apps settings for CinderLiber.");
                    }
                })
                .setNegativeButton("Later", null).show();
    }

    private void toast(String text) {
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }
}
