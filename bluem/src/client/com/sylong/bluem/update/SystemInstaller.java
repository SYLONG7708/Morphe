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

/** Replacing an in-use service can kill its client too. The OS owns the progress/completion task. */
final class SystemInstaller {
    private SystemInstaller() {}

    static Intent forUpdate(Activity activity, UpdatePolicy.Item item) {
        if (!UpdatePolicy.YOUTUBE.equals(activity.getPackageName())) return null;
        boolean replacingService = false;
        if (UpdatePolicy.MICROG.equals(item.pkg)) {
            try {
                activity.getPackageManager().getApplicationInfo(UpdatePolicy.MICROG, 0);
                replacingService = true;
            } catch (PackageManager.NameNotFoundException absent) {
                // A clean install has no existing service clients. Keep the automatic first-run return.
            } catch (RuntimeException unavailable) { return null; }
        }
        if (!UpdatePolicy.separateInstaller(item.pkg, replacingService)) return null;
        Uri file = new Uri.Builder().scheme("content").authority(activity.getPackageName() + ".bluem.updates")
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
