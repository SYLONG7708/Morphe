package com.sylong.bluem.update;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/** Keep first-time service setup separate from playback initialization. */
public final class EntryActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        boolean ready = StartupSupport.hasService(this);
        String destination = ready ? "com.google.android.apps.youtube.app.watchwhile.MainActivity"
            : SetupActivity.class.getName();
        try {
            Intent launch = new Intent(getIntent()).setClassName(getPackageName(), destination);
            launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            Log.i("BlueMUpdates", ready ? "LAUNCH_ENTRY_PLAYBACK" : "LAUNCH_ENTRY_SETUP");
            startActivity(launch);
        } finally {
            finish();
        }
    }
}
