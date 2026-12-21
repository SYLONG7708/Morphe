package com.sylong.bluem.update;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.util.Log;

/** The OS can stop our entire UID during SELF replacement. Let its own task show completion. */
final class SystemInstaller {
    private SystemInstaller() {}

    static Intent selfUpdate(Activity activity, UpdatePolicy.Item item) {
        if (!activity.getPackageName().equals(item.pkg) || !UpdatePolicy.YOUTUBE.equals(item.pkg)) return null;
        Uri file = new Uri.Builder().scheme("content").authority(item.pkg + ".bluem.updates")
            .appendPath(item.sha256 + ".apk").build();
        Intent open = new Intent(Intent.ACTION_VIEW).setDataAndType(file, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(Intent.EXTRA_RETURN_RESULT, false);
        open.setClipData(ClipData.newRawUri("Blue M", file));
        try {
            PackageManager pm = activity.getPackageManager();
            for (String name : new String[]{"com.google.android.packageinstaller", "com.android.packageinstaller"}) {
                open.setPackage(name);
                ResolveInfo target = pm.resolveActivity(open, PackageManager.MATCH_DEFAULT_ONLY | PackageManager.MATCH_SYSTEM_ONLY);
                ActivityInfo info = target == null ? null : target.activityInfo;
                if (info != null && info.exported && info.enabled && name.equals(info.packageName)
                        && info.applicationInfo != null && (info.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0) {
                    return open.setClassName(name, info.name);
                }
            }
        } catch (RuntimeException unavailable) {
            Log.w("BlueMUpdates", "SYSTEM_INSTALLER_LOOKUP_UNAVAILABLE");
        }
        return null; // Never send an APK to an arbitrary viewer. Use PackageInstaller instead.
    }
}
