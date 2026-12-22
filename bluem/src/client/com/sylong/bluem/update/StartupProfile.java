package com.sylong.bluem.update;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import android.view.Choreographer;
import androidx.profileinstaller.ProfileInstaller;

/** Only the UI process submits a profile. AndroidX keys its skip file by lastUpdateTime. */
final class StartupProfile {
    private static final String TAG = "BlueMProfile";
    private static boolean scheduled; // Activity lifecycle callbacks run on the main thread.

    static void schedule(Context app) {
        if (scheduled) return;
        try {
            if (!app.getPackageName().equals(Application.getProcessName())) return;
            scheduled = true;
            Choreographer.getInstance().postFrameCallback(time ->
                new Handler(Looper.getMainLooper()).postDelayed(() -> startWorker(app), 5000));
        } catch (RuntimeException | LinkageError failure) {
            Log.w(TAG, "PROFILE_SCHEDULE_SKIPPED", failure);
        }
    }

    private static void startWorker(Context app) {
        try {
            new Thread(() -> submit(app), "BlueM-Profile").start();
        } catch (RuntimeException | LinkageError failure) {
            Log.w(TAG, "PROFILE_THREAD_SKIPPED", failure);
        }
    }

    private static void submit(Context app) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            ProfileInstaller.writeProfile(app, Runnable::run, new ProfileInstaller.DiagnosticsCallback() {
                @Override public void onDiagnosticReceived(int code, Object data) {}
                @Override public void onResultReceived(int code, Object data) {
                    if (code == ProfileInstaller.RESULT_INSTALL_SUCCESS)
                        Log.i(TAG, "PROFILE_INSTALLED");
                    else if (code == ProfileInstaller.RESULT_ALREADY_INSTALLED)
                        Log.i(TAG, "PROFILE_ALREADY_INSTALLED");
                    else Log.w(TAG, "PROFILE_SKIPPED result=" + code);
                }
            });
        } catch (RuntimeException | LinkageError failure) {
            // An unsupported ROM must never block launch, playback, or an update.
            Log.w(TAG, "PROFILE_UNAVAILABLE", failure);
        }
    }

    private StartupProfile() {}
}
