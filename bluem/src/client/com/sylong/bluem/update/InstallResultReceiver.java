package com.sylong.bluem.update;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.util.Log;

/** Explicit, non-exported receiver, addressed by a mutable OS callback PendingIntent. */
public final class InstallResultReceiver extends BroadcastReceiver {
    static final int NO_RESULT = Integer.MIN_VALUE;
    static volatile Intent pendingAction;
    @Override public void onReceive(Context context, Intent intent) {
        SharedPreferences p = context.getSharedPreferences("bluem_updates", Context.MODE_PRIVATE);
        int expected = p.getInt("install_session", -1);
        int id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -2);
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (!UpdatePolicy.isCurrentCallback(expected, id, p.getInt("confirmation_shown", -1),
                status == PackageInstaller.STATUS_PENDING_USER_ACTION)) return;
        Log.i("BlueMUpdates", "INSTALL_RESULT session=" + id + " status=" + status);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            try { pendingAction = intent.getParcelableExtra(Intent.EXTRA_INTENT); }
            catch (RuntimeException badIntent) {
                pendingAction = null;
                Log.w("BlueMUpdates", "INVALID_SYSTEM_CONFIRMATION");
            }
            p.edit().putBoolean("install_confirmation_pending", true)
                .putString("update_status", "system_confirmation_required").commit();
        } else {
            pendingAction = null;
            p.edit().remove("confirmation_shown").remove("install_session").remove("installer_launched").remove("install_confirmation_pending")
                .putInt("install_result", status).putLong("install_result_time", System.currentTimeMillis())
                .putString("update_status", status == PackageInstaller.STATUS_SUCCESS ? "verifying_installed_apk" : "install_not_completed")
                .remove("install_retry_after").commit();
        }
        StandaloneUpdates.onInstallerResult(id, status);
    }
}
