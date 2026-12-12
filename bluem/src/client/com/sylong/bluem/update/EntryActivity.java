package com.sylong.bluem.update;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/** Keep first-time service setup separate from playback initialization. */
public final class EntryActivity extends Activity {
    private static final int URI_GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION
        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        boolean ready = StartupSupport.hasService(this);
        String destination = ready ? "com.google.android.apps.youtube.app.watchwhile.MainActivity"
            : SetupActivity.class.getName();
        try {
            Intent request = getIntent();
            Intent launch = new Intent(request).setClassName(getPackageName(), destination);
            launch.setSelector(null);
            // The launcher already opened this task. The destination must start within it.
            launch.setFlags(request.getFlags() & URI_GRANTS);
            Log.i("BlueMUpdates", ready ? "LAUNCH_ENTRY_PLAYBACK" : "LAUNCH_ENTRY_SETUP");
            startActivity(launch);
        } finally {
            finish();
        }
    }
}
