package com.sylong.bluem.update;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.util.Log;
import android.webkit.WebView;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** A sandbox can exist without supporting the multi-megabyte player script. */
final class StreamRuntime {
    private static final String ENGINE = "app.morphe.extension.shared.spoof.js.JavaScriptEngineSupport";
    private static final String SANDBOX = "androidx.javascriptengine.JavaScriptSandbox";
    private static boolean prepared, largeScripts;
    // A transient bind error must never result in an update prompt.
    private static volatile WebViewAdvice.State advice = WebViewAdvice.State.UNKNOWN;
    private static volatile String inspectedId = "";
    static WebViewAdvice.State advice() { return advice; }
    static String inspectedId() { return inspectedId; }
    // The worker only publishes a successful result after closing the JS sandbox.
    private static volatile String pendingRuntime;
    private static String runtimeId() {
        try {
            PackageInfo info = WebView.getCurrentWebViewPackage();
            return info == null || info.packageName == null ? "" : info.packageName + "/" + info.getLongVersionCode();
        } catch (RuntimeException | LinkageError unavailable) {
            Log.i("BlueMRecovery", "WEBVIEW_ID_UNAVAILABLE");
            return "";
        }
    }
    static boolean pending() { return pendingRuntime != null; }

    /** Called only at an idle, foreground home screen. Never replace an active player. */
    static synchronized boolean adoptAtIdle() throws Exception {
        String verified = pendingRuntime;
        if (verified == null || largeScripts) return false;
        pendingRuntime = null;
        if (verified.isEmpty() || !verified.equals(runtimeId())) return false;
        Class<?> engine = Class.forName(ENGINE);
        // Restore the previous supported state that we temporarily suspended for the probe.
        engine.getMethod("setDeviceSupportsJsEngine", boolean.class).invoke(null, true);
        largeScripts = Boolean.TRUE.equals(engine.getMethod("supportsJavaScriptEngine").invoke(null));
        return largeScripts;
    }

    static synchronized boolean supportsScripts(Context context) throws Exception {
        Class<?> engine = Class.forName(ENGINE);
        if (!prepared) {
            boolean basic = Boolean.TRUE.equals(engine.getMethod("supportsJavaScriptEngine").invoke(null));
            String runtime = runtimeId();
            SharedPreferences prefs = context.getSharedPreferences("bluem_updates", Context.MODE_PRIVATE);
            boolean verified = !runtime.isEmpty() && runtime.equals(prefs.getString("js_feature_runtime", ""));
            largeScripts = basic && verified && prefs.getBoolean("js_large_scripts", false);
            inspectedId = runtime;
            advice = WebViewAdvice.result(!runtime.isEmpty(), basic, verified, largeScripts);
            if (!largeScripts) {
                // Do this before MainActivity.onCreate starts the first player request.
                engine.getMethod("setDeviceSupportsJsEngine", boolean.class).invoke(null, false);
            }
            prepared = true;
            if (basic && !verified && !runtime.isEmpty()) probe(context.getApplicationContext(), prefs, runtime);
            Log.i("BlueMRecovery", "SCRIPT_RUNTIME basic=" + basic + " verified=" + verified
                + " large_scripts=" + largeScripts);
        }
        // Upstream can disable the engine after an actual runtime failure.
        return largeScripts && Boolean.TRUE.equals(engine.getMethod("supportsJavaScriptEngine").invoke(null));
    }

    private static void probe(Context context, SharedPreferences prefs, String runtime) {
        Thread worker = new Thread(() -> {
            Object sandbox = null;
            boolean confirmed = false, tested = false;
            Future<?> pending = null;
            try {
                Class<?> type = Class.forName(SANDBOX);
                pending = (Future<?>) type.getMethod("createConnectedInstanceAsync", Context.class).invoke(null, context);
                sandbox = pending.get(8, TimeUnit.SECONDS);
                // This public constant is inlined and removed by the upstream APK shrinker.
                String feature = "JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT";
                boolean supported = Boolean.TRUE.equals(type.getMethod("isFeatureSupported", String.class).invoke(sandbox, feature));
                prefs.edit().putString("js_feature_runtime", runtime).putBoolean("js_large_scripts", supported).apply();
                confirmed = supported;
                tested = true;
                Log.i("BlueMRecovery", "SCRIPT_FEATURE_VERIFIED large_scripts=" + supported);
            } catch (Exception | LinkageError error) {
                // A transient bind/timeout is not cached as a permanent incompatibility.
                Log.w("BlueMRecovery", "SCRIPT_FEATURE_CHECK_DEFERRED " + error.getClass().getSimpleName());
            } finally {
                if (sandbox != null) {
                    try { sandbox.getClass().getMethod("close").invoke(sandbox); }
                    catch (Exception | LinkageError ignored) { confirmed = false; tested = false; }
                } else if (pending != null) {
                    try { pending.cancel(true); } catch (RuntimeException ignored) {}
                }
                if (confirmed) pendingRuntime = runtime;
                advice = tested ? WebViewAdvice.result(true, true, true, confirmed)
                    : WebViewAdvice.State.RETRY;
            }
        }, "BlueM-script-capability");
        worker.setDaemon(true);
        worker.start();
    }
    private StreamRuntime() {}
}
