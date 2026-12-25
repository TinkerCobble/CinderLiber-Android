package local.cindercat.reader.update;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

public final class UpdateInstallReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
            AutoUpdateJob.rescheduleIfEnabled(context);
            return;
        }
        int id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        int code = intent.getIntExtra(AutoUpdateJob.INSTALL_CODE, 0);
        if (id < 0 || code < 1) return;
        var preferences = UpdateClient.preferences(context);
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_SUCCESS) {
            preferences.edit().remove(AutoUpdateJob.MANUAL_CODE).apply();
        } else if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            preferences.edit().putInt(AutoUpdateJob.MANUAL_CODE, code).apply();
            try {
                context.getPackageManager().getPackageInstaller().abandonSession(id);
            } catch (SecurityException | IllegalArgumentException ignored) {
                // The installer may already have closed the session.
            }
        }
    }
}
