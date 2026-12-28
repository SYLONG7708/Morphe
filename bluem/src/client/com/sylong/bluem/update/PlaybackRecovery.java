package com.sylong.bluem.update;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.service.notification.StatusBarNotification;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.FrameLayout;
import android.view.Gravity;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.*;

/** Uses Morphe's own player/controller API. Never reads credentials or clears application data. */
public final class PlaybackRecovery {
    private static final String TAG = "BlueMRecovery";
    private static final String VIDEO = "app.morphe.extension.youtube.patches.VideoInformation";
    private static final String SETTINGS = "app.morphe.extension.youtube.settings.Settings";
    private static final String SHARED = "app.morphe.extension.shared.spoof.SpoofVideoStreamsPatch";
    private static final String CLIENT = "app.morphe.extension.shared.spoof.ClientType";
    private static final String LOAD = "app.morphe.extension.youtube.patches.LoadVideoPatch";
    private static java.lang.reflect.Method reloadVideo;
    private static final String STATE = "app.morphe.extension.youtube.shared.VideoState";
    private static final String TYPE = "app.morphe.extension.youtube.shared.PlayerType";
    private static final List<String> ALLOWED = ClientPolicy.ALLOWED;
    private static final String STREAMS = "app.morphe.extension.shared.spoof.requests.StreamingDataRequest";
    private static final String JS = "app.morphe.extension.shared.spoof.js.JavaScriptEngineSupport";
    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static final RecoveryPolicy policy = new RecoveryPolicy();
    private static final Map<String, Method> methods = new HashMap<>();
    private static final Set<String> tried = new HashSet<>();
    private static WeakReference<Activity> activity = new WeakReference<>(null);
    private static Context app;
    private static SharedPreferences prefs;
    private static boolean started, available, activePlayback;
    private static String currentVideo = "", chosen = "TV_SABR", healthyVideo = "", lastFailure = "";
    private static long healthySince, previousPosition = -1, activeUntil, lastGoodPosition, lastProgressAt;
    private static MediaController mediaController;
    private static long mediaLookupAt;
    static volatile boolean qaForceStall;
    static volatile boolean qaOffline;
    private static View qaErrorView;
    private static long diagnosticAt;
    private static boolean jsSupported;
    private static final Set<String> supportedClients = new HashSet<>(), jsClients = new HashSet<>();
    private static String observedClient = "";
    private static long observedSince;

    private static Object call(String cls, String name) throws Exception {
        String key = cls + "/" + name;
        Method method = methods.get(key);
        if (method == null) { method = Class.forName(cls).getMethod(name); methods.put(key, method); }
        return method.invoke(null);
    }
    private static void saveSetting(String name, Object value) throws Exception {
        Object setting = Class.forName(SETTINGS).getField(name).get(null);
        for (Method m : setting.getClass().getMethods()) {
            if (m.getName().equals("save") && m.getParameterTypes().length == 1
                    && m.getParameterTypes()[0].isInstance(value)) { m.invoke(setting, value); return; }
        }
        throw new NoSuchMethodException("Setting.save");
    }
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object client(String name) throws Exception {
        if (!ALLOWED.contains(name)) throw new IllegalArgumentException("Unsupported client");
        return Enum.valueOf((Class) Class.forName(CLIENT), name);
    }
    private static List<String> order() {
        String value = prefs.getString("playback_clients", "TV_SABR,ANDROID_CREATOR,TV_SIMPLY");
        return ClientPolicy.compatible(Arrays.asList(value.split(",")), supportedClients, jsClients, jsSupported);
    }
    private static void inspectCapabilities() throws Exception {
        jsSupported = StreamRuntime.supportsScripts(app);
        for (String name : ALLOWED) {
            try {
                Object value = client(name);
                supportedClients.add(name);
                if (value.getClass().getField("requireJS").getBoolean(value)) jsClients.add(name);
            } catch (IllegalArgumentException unavailableClient) { /* Upstream removed a client. */ }
        }
        boolean reuse = ClientPolicy.reuseAutomaticHistory(prefs.contains("stream_js_supported"),
                prefs.getBoolean("stream_js_supported", false), jsSupported);
        SharedPreferences.Editor state = prefs.edit().putBoolean("stream_js_supported", jsSupported)
            .putString("compatible_clients", String.join(",", order()));
        if (!reuse) {
            String proven = prefs.getString("healthy_client_long", "");
            boolean confirmed = "healthy".equals(prefs.getString("recovery_status", ""));
            if (!ClientPolicy.retainConfirmed(prefs.contains("stream_js_supported"), proven, confirmed,
                    order(), jsClients, prefs.getLong("client_failed_until_" + proven, 0),
                    System.currentTimeMillis())) {
                state.remove("healthy_client").remove("healthy_client_long");
                if (confirmed) state.remove("recovery_status");
            } else Log.i(TAG, "RETAIN_CONFIRMED_COMPATIBLE_CLIENT");
            observedClient = "";
            observedSince = healthySince = 0;
            Log.i(TAG, "PLAYBACK_CAPABILITY_RECHECK");
        }
        state.apply();
        Log.i(TAG, "CAPABILITIES javascript=" + jsSupported + " clients=" + order());
    }
    private static String actualClient() {
        try {
            String friendly = String.valueOf(call(STREAMS, BuildConfig.PLAYBACK_CLIENT_API));
            String signedInSuffix = " Signed in";
            if (friendly.endsWith(signedInSuffix)) {
                friendly = friendly.substring(0, friendly.length() - signedInSuffix.length());
            }
            for (String name : order()) {
                Object value = client(name);
                if (friendly.equals(value.getClass().getField("friendlyName").get(value))) return name;
            }
            if ((friendly.equals("TV Wii U") || friendly.equals("TV Downgraded")) && order().contains("TV_SABR")) return "TV_SABR";
        } catch (Exception ignored) { /* Never label an unknown fallback as a healthy preferred client. */ }
        return "";
    }
    private static String selectInitialClient() {
        Map<String, Long> blocked = new HashMap<>();
        for (String name : ALLOWED) blocked.put(name, prefs.getLong("client_failed_until_" + name, 0));
        String selected = "";
        try { selected = String.valueOf(call(SHARED, "getPreferredClient")); } catch (Exception ignored) {}
        String last = prefs.getString("active_client", "");
        String explicit = ClientPolicy.preferred(selected, last, prefs.getString("manual_client", ""));
        if (!explicit.isEmpty() && ALLOWED.contains(explicit) && !explicit.equals(prefs.getString("manual_client", "")))
            prefs.edit().putString("manual_client", explicit).apply();
        String healthy = prefs.getString("healthy_client_long", "");
        return ClientPolicy.choose(order(), explicit, healthy, blocked, System.currentTimeMillis());
    }
    private static void applyClient(String name) throws Exception {
        if (!order().contains(name)) throw new IllegalArgumentException("Client cannot execute on this device");
        Object preferred = client(name);
        List<Object> availableClients = new ArrayList<>();
        for (String s : order()) if (!tried.contains(s)) availableClients.add(client(s));
        saveSetting("SPOOF_VIDEO_STREAMS_CLIENT_TYPE", preferred);
        Class.forName(SHARED).getMethod("setClientsToUse", List.class, Class.forName(CLIENT))
            .invoke(null, availableClients, preferred);
        chosen = name;
        prefs.edit().putString("active_client", name).apply();
        Log.i(TAG, "CLIENT_SELECTED " + name);
    }
    static void prepare(Context context) {
        if (!BuildConfig.RECOVERY_AVAILABLE) return;
        app = context.getApplicationContext();
        prefs = app.getSharedPreferences("bluem_updates", Context.MODE_PRIVATE);
        try {
            inspectCapabilities();
            String initial = selectInitialClient();
            if (initial != null) applyClient(initial);
        } catch (Exception error) {
            Log.w(TAG, "EARLY_PREPARE_DEFERRED " + error.getClass().getSimpleName());
        }
    }
    public static void resume(Activity a) {
        activity = new WeakReference<>(a);
        Log.i(TAG, "WATCH_ATTACHED " + a.getClass().getSimpleName());
        if (started) return;
        started = true; app = a.getApplicationContext();
        prefs = app.getSharedPreferences("bluem_updates", Context.MODE_PRIVATE);
        if (!BuildConfig.RECOVERY_AVAILABLE) {
            prefs.edit().putString("recovery_status", "upstream_playback").apply();
            return;
        }
        handler.postDelayed(() -> {
            try {
                // Resolve required APIs before changing a setting. A future incompatible upstream fails safely.
                call(VIDEO, "getVideoTime"); call(VIDEO, "getVideoId"); call(STATE, "getCurrent");
                Class<?> loader = Class.forName(LOAD);
                try {
                    reloadVideo = loader.getMethod("openUrl", String.class, boolean.class);
                } catch (NoSuchMethodException olderPatches) {
                    reloadVideo = loader.getMethod("openVideoIntentWithInternalContext", String.class);
                }
                call(VIDEO, "getPlayerResponseVideoId"); call(VIDEO, "getPlaylistId");
                Class.forName(SHARED).getMethod("setClientsToUse", List.class, Class.forName(CLIENT));
                saveSetting("SPOOF_VIDEO_STREAMS", Boolean.TRUE);
                inspectCapabilities();
                String initial = selectInitialClient();
                if (initial == null) throw new IllegalStateException("No compatible streaming client");
                applyClient(initial);
                available = true;
                Log.i(TAG, "READY interval_ms=1000 buffering_ms=" + timeout());
            } catch (Exception | LinkageError e) {
                prefs.edit().putString("recovery_status", "compatibility_update_required").apply();
                Log.w(TAG, "UNAVAILABLE " + e.getClass().getSimpleName());
            }
            handler.post(tick);
        }, 400);
    }
    public static void pause(Activity a) {
        if (activity.get() == a) activity.clear();
    }
    public static boolean isPlaybackActive() {
        long now = SystemClock.elapsedRealtime();
        if (activePlayback || now < activeUntil) return true;
        if (app == null) return false;
        PlaybackState media = mediaState(activity.get(), now);
        // Recheck the live session at the installation boundary, including the
        // first second of a new video, while the periodic sample can still be stale.
        if (media != null && PlaybackSignals.liveTransport(media.getState(), policy.waiting())) return true;
        if (available && (policy.waiting() || (media != null
                && (media.getState() == PlaybackState.STATE_PAUSED || media.getState() == PlaybackState.STATE_STOPPED)))) {
            return false;
        }
        try {
            String state = String.valueOf(call(STATE, "getCurrent"));
            return "PLAYING".equals(state) || "BUFFERING".equals(state);
        } catch (Exception | LinkageError unavailable) {
            return false;
        }
    }
    public static boolean online(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities caps = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork());
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (RuntimeException restricted) { return false; }
    }
    private static long timeout() { return Math.max(4000, Math.min(30000, prefs.getLong("buffering_ms", 6000))); }
    private static boolean loading(Activity a) {
        for (String id : new String[]{"player_loading_view_thin", "player_loading_view"}) {
            int resource = a.getResources().getIdentifier(id, "id", app.getPackageName());
            View view = resource == 0 ? null : a.findViewById(resource);
            if (view != null && view.isShown() && view.getAlpha() > 0 && view.getWidth() > 0) return true;
        }
        return false;
    }
    private static boolean visible(View view) {
        return view != null && view.isShown() && view.getAlpha() > 0 && view.getWidth() > 0 && view.getHeight() > 0;
    }
    private static String visibleErrorText(View view) {
        if (!visible(view)) return "";
        StringBuilder text = new StringBuilder();
        ArrayDeque<View> pending = new ArrayDeque<>(); pending.add(view);
        int count = 0;
        while (!pending.isEmpty() && count++ < 80 && text.length() < 2048) {
            View current = pending.removeFirst();
            if (!visible(current)) continue;
            if (current instanceof TextView) text.append(((TextView) current).getText()).append(' ');
            if (current.getContentDescription() != null) text.append(current.getContentDescription()).append(' ');
            if (current instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) current;
                for (int i = 0; i < group.getChildCount(); i++) pending.addLast(group.getChildAt(i));
            }
        }
        return text.toString();
    }
    private static View find(Activity a, String name) {
        if (a == null) return null;
        int id = a.getResources().getIdentifier(name, "id", app.getPackageName());
        return id == 0 ? null : a.findViewById(id);
    }
    private static boolean localSession() {
        try {
            MediaController.PlaybackInfo info = mediaController == null ? null : mediaController.getPlaybackInfo();
            return info != null && info.getPlaybackType() == MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL;
        } catch (RuntimeException unavailable) { return false; }
    }
    private static PlaybackState mediaState(Activity a, long now) {
        try {
            if (a != null && a.getMediaController() != null) mediaController = a.getMediaController();
            if (now >= mediaLookupAt) {
                mediaLookupAt = now + 15000;
                // Apps may inspect their own media notification without notification-listener access.
                NotificationManager manager = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
                for (StatusBarNotification notification : manager.getActiveNotifications()) {
                    Object token = notification.getNotification().extras.getParcelable(Notification.EXTRA_MEDIA_SESSION);
                    if (token instanceof MediaSession.Token) {
                        mediaController = new MediaController(app, (MediaSession.Token) token); break;
                    }
                }
            }
            return mediaController == null ? null : mediaController.getPlaybackState();
        } catch (RuntimeException unavailable) { return null; }
    }
    /** A QA-only real error view exercises the same visibility path as YouTube's error overlay. */
    static void qaError(String message) {
        if (!BuildConfig.QA) return;
        handler.post(() -> {
            clearQaError();
            if (message == null) return;
            Activity a = activity.get();
            if (a == null) { Log.w(TAG, "QA_ERROR_NO_WATCH_ACTIVITY"); return; }
            TextView messageView = new TextView(a);
            messageView.setText(message); messageView.setTextSize(22); messageView.setTextColor(0xffffffff);
            messageView.setBackgroundColor(0xee202020); messageView.setGravity(Gravity.CENTER);
            FrameLayout container = new FrameLayout(a);
            container.addView(messageView, new FrameLayout.LayoutParams(-1, -1));
            qaErrorView = container;
            qaErrorView.setId(a.getResources().getIdentifier("player_error_view", "id", app.getPackageName()));
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(900, 250, Gravity.CENTER);
            a.addContentView(qaErrorView, p);
            Log.i(TAG, "QA_ERROR_VIEW_VISIBLE activity=" + a.getClass().getSimpleName());
        });
    }
    static void qaInternal() {
        if (!BuildConfig.QA) return;
        handler.post(() -> {
            try {
                String id = (String) call(VIDEO, "getVideoId");
                long position = (Long) call(VIDEO, "getVideoTime");
                reload(id, position);
                handler.postDelayed(() -> {
                    try { Class.forName(VIDEO).getMethod("seekTo", long.class).invoke(null, Math.max(0, position)); }
                    catch (Exception e) { Log.w(TAG, "QA_INTERNAL_SEEK_FAILED " + e.getClass().getSimpleName()); }
                }, 3000);
            } catch (Exception e) { Log.w(TAG, "QA_INTERNAL_FAILED " + e.getClass().getSimpleName()); }
        });
    }
    static void qaStatus() {
        if (!BuildConfig.QA) return;
        handler.post(() -> {
            try {
                Log.i(TAG, "QA_STATUS chosen=" + chosen + " actual=" + actualClient()
                    + " healthy=" + prefs.getString("healthy_client", "") + " javascript=" + jsSupported
                    + " position=" + call(VIDEO, "getVideoTime") + " available=" + available
                    + " attempts=" + policy.attempts() + " status=" + prefs.getString("recovery_status", ""));
            } catch (Exception e) { Log.w(TAG, "QA_STATUS_FAILED " + e.getClass().getSimpleName()); }
        });
    }
    private static void clearQaError() {
        if (qaErrorView != null) {
            if (qaErrorView.getParent() instanceof ViewGroup) ((ViewGroup) qaErrorView.getParent()).removeView(qaErrorView);
            qaErrorView = null;
        }
    }
    private static void reload(String id, long position) throws Exception {
        if (reloadVideo == null) throw new IllegalStateException("Playback reload API unavailable");
        boolean opensWatchUrl = reloadVideo.getName().equals("openUrl");
        Uri.Builder target = opensWatchUrl
            ? new Uri.Builder().scheme("https").authority("www.youtube.com").path("watch").appendQueryParameter("v", id)
            : new Uri.Builder().scheme("vnd.youtube").authority(id);
        String playlist = (String) call(VIDEO, "getPlaylistId");
        if (playlist != null && !playlist.isEmpty()) target.appendQueryParameter("list", playlist);
        if (position > 0) target.appendQueryParameter("t", (position / 1000) + "s");
        String address = target.build().toString();
        if (opensWatchUrl) {
            if (!Boolean.TRUE.equals(reloadVideo.invoke(null, address, true))) {
                throw new IllegalStateException("Morphe did not open the recovery target");
            }
        } else {
            call("app.morphe.extension.youtube.patches.playback.speed.RememberPlaybackSpeedPatch", "preservePlaybackParametersForReload");
            reloadVideo.invoke(null, address.substring("vnd.youtube://".length()));
        }
    }
    private static final Runnable tick = new Runnable() {
        @Override public void run() {
            try { sample(); }
            catch (Exception | LinkageError e) { Log.w(TAG, "SAMPLE_SKIPPED " + e.getClass().getSimpleName()); }
            finally { handler.postDelayed(this, 1000); }
        }
    };
    private static void sample() throws Exception {
        if (!available) return;
        if (jsSupported && !StreamRuntime.supportsScripts(app)) {
            inspectCapabilities();
            String compatible = selectInitialClient();
            if (compatible != null && !order().contains(chosen)) applyClient(compatible);
            Log.i(TAG, "SCRIPT_RUNTIME_DISABLED_AFTER_FAILURE");
        }
        Activity a = activity.get();
        long now = SystemClock.elapsedRealtime();
        String id = (String) call(VIDEO, "getVideoId");
        if (id == null || !id.matches("[A-Za-z0-9_-]{11}")) id = (String) call(VIDEO, "getPlayerResponseVideoId");
        if (id == null) id = "";
        long position = (Long) call(VIDEO, "getVideoTime");
        long length = (Long) call(VIDEO, "getVideoLength");
        String state = String.valueOf(call(STATE, "getCurrent"));
        String type = String.valueOf(call(TYPE, "getCurrent"));
        PlaybackState media = mediaState(a, now);
        int mediaCode = media == null ? -1 : media.getState();
        View errorView = BuildConfig.QA && qaErrorView != null ? qaErrorView : find(a, "player_error_view");
        boolean errorVisible = visible(errorView);
        String errorText = visibleErrorText(errorView);
        boolean stateError = PlaybackSignals.stateError(state, mediaCode,
            position > previousPosition && position - previousPosition < 5000);
        PlaybackSignals.Failure failure = PlaybackSignals.failure(errorVisible, errorText, stateError);
        boolean blocked = failure == PlaybackSignals.Failure.ACCOUNT || failure == PlaybackSignals.Failure.CONTENT;
        boolean error = failure != PlaybackSignals.Failure.NONE && !blocked;
        boolean paused = PlaybackSignals.paused(state, mediaCode, errorVisible || stateError);
        boolean regular = type.startsWith("WATCH_WHILE_") && !type.contains("DISMISSED")
            && !(Boolean) call(VIDEO, "lastVideoIdIsShort");
        boolean spinner = a != null && (loading(a) || mediaCode == PlaybackState.STATE_BUFFERING);
        if (position < 0 || (error && position == 0)) {
            if (media != null && media.getPosition() > 0) position = media.getPosition();
            else position = PlaybackSignals.resumePosition(position, id.equals(currentVideo) ? lastGoodPosition : 0, error);
        }
        boolean progressing = PlaybackSignals.progressing(previousPosition, position);
        boolean focusedWatch = regular && a != null && !a.isFinishing() && !a.isDestroyed()
                && a.hasWindowFocus() && id.matches("[A-Za-z0-9_-]{11}")
                && ("WATCH_WHILE_MAXIMIZED".equals(type) || "WATCH_WHILE_FULLSCREEN".equals(type));
        boolean connecting = !spinner && mediaCode == PlaybackState.STATE_CONNECTING
                && PlaybackSignals.localConnecting(focusedWatch, localSession(), state, mediaCode,
                    progressing, paused, blocked || error);
        if (StreamRuntime.pending() && PlaybackSignals.safeRuntimeChange(
                a != null && !a.isFinishing() && !a.isDestroyed() && a.hasWindowFocus(),
                type, state, mediaCode, activePlayback || now < activeUntil || spinner || error || blocked, progressing)
                && StreamRuntime.adoptAtIdle()) {
            inspectCapabilities();
            String compatible = selectInitialClient();
            if (compatible != null && !compatible.equals(chosen)) applyClient(compatible);
            Log.i(TAG, "SCRIPT_RUNTIME_READY_AT_IDLE");
        }
        if (progressing || Math.abs(position - previousPosition) >= 250 || paused || spinner || lastProgressAt == 0)
            lastProgressAt = now;
        boolean silentStall = mediaCode == PlaybackState.STATE_PLAYING && now - lastProgressAt >= 20000;
        // Some upstream builds leave VideoState null until the first pause/resume event.
        // Progress and an open player still block installation, including Shorts/background audio.
        activePlayback = PlaybackSignals.activePlayback(paused, progressing, blocked, policy.waiting(), error,
            spinner, silentStall, PlaybackSignals.playerOpen(id, type, state, mediaCode))
            || (!blocked && !error && !silentStall && PlaybackSignals.liveTransport(mediaCode, policy.waiting()));
        if (activePlayback) activeUntil = now + 30000;
        if (!id.isEmpty() && !id.equals(currentVideo)) {
            currentVideo = id; tried.clear(); healthyVideo = id; healthySince = now; lastGoodPosition = 0;
            observedClient = ""; observedSince = now;
        }
        boolean rebuildingAtZero = position == 0 && policy.lastSwitch() > 0
            && now - policy.lastSwitch() < 15000 && (spinner || mediaCode == PlaybackState.STATE_BUFFERING
                || mediaCode == PlaybackState.STATE_CONNECTING);
        if (!error && !blocked && position >= 0 && !rebuildingAtZero) lastGoodPosition = position;
        if (!progressing || spinner || paused || error || blocked) healthySince = now;
        // Record the client that delivered working media, not merely the requested preference.
        String actual = progressing && !spinner && !paused && !error && !blocked && regular ? actualClient() : "";
        if (actual.isEmpty() || !actual.equals(observedClient)) {
            observedClient = actual; observedSince = now;
        } else if (now - observedSince >= 90000 && (!actual.equals(prefs.getString("healthy_client_long", ""))
                || !actual.equals(chosen) || !"healthy".equals(prefs.getString("recovery_status", "")))) {
            prefs.edit().putString("healthy_client", actual).putString("healthy_client_long", actual).putLong("client_failed_until_" + actual, 0)
                .putString("recovery_status", "healthy").apply();
            tried.clear(); applyClient(actual);
            Log.i(TAG, "HEALTHY_SOURCE_CONFIRMED " + actual + " progress_ms=" + (now - observedSince));
        }
        if (progressing && regular && id.matches("[A-Za-z0-9_-]{11}") && !actual.isEmpty()
                && id.equals(healthyVideo) && healthySince > 0 && now - healthySince >= 90000
                && (!chosen.equals(prefs.getString("healthy_client", ""))
                    || !"healthy".equals(prefs.getString("recovery_status", "")))) {
            prefs.edit().putString("recovery_status", "healthy").apply();
            Log.i(TAG, "HEALTHY_90_SECONDS " + chosen);
        }
        previousPosition = position;
        boolean eligible = a != null && !a.isFinishing() && regular && !blocked
            && id.matches("[A-Za-z0-9_-]{11}") && !(length > 0 && position >= length - 1500);
        boolean connected = online(app) && !(BuildConfig.QA && qaOffline);
        String reason = !connected ? "network_unavailable" : blocked ? failure.name().toLowerCase(Locale.ROOT)
            : failure == PlaybackSignals.Failure.NETWORK ? "server_or_network_error"
            : error ? "player_error" : connecting ? "local_connecting"
            : spinner ? "buffering" : silentStall ? "progress_stopped" : "none";
        if (!reason.equals(lastFailure)) {
            lastFailure = reason;
            prefs.edit().putString("last_playback_condition", reason).apply();
            if (!reason.equals("none")) Log.i(TAG, "CONDITION " + reason + " media_state=" + mediaCode);
        }
        boolean qaStall = BuildConfig.QA && a != null && position >= 15000 && qaForceStall;
        if (now - diagnosticAt > (BuildConfig.QA ? 10000 : 60000)) {
            diagnosticAt = now;
            Log.i(TAG, "SAMPLE state=" + state + " media=" + mediaCode + " type=" + type + " position=" + position
                + " loading=" + spinner + " error_view=" + errorVisible + " eligible=" + eligible
                + " activity=" + (a == null ? "none" : a.getClass().getSimpleName()) + " active=" + activePlayback + " fault=" + qaStall);
        }
        RecoveryPolicy.Action action = policy.sample(now, id, qaStall ? 15000 : position, eligible, connected, paused,
            spinner || qaStall || silentStall, error, timeout(), connecting);
        if (action == RecoveryPolicy.Action.NONE) return;
        if (action == RecoveryPolicy.Action.EXHAUSTED) {
            prefs.edit().putString("recovery_status", "waiting_for_network_or_update").apply();
            StandaloneUpdates.requestCheck();
            Log.w(TAG, "RECOVERY_LIMIT_REACHED");
            return;
        }
        if ("none".equals(reason)) reason = "buffering_without_progress";
        String next = chosen;
        if (action == RecoveryPolicy.Action.REFRESH) tried.clear();
        else {
            long wallNow = System.currentTimeMillis();
            Map<String, Long> blockedUntil = new HashMap<>();
            for (String option : order())
                blockedUntil.put(option, prefs.getLong("client_failed_until_" + option, 0));
            String alternate = ClientPolicy.nextAvailable(order(), tried, blockedUntil, wallNow, chosen);
            if (alternate != null) {
                prefs.edit().putLong("client_failed_until_" + chosen, wallNow + 600000).apply();
                tried.add(chosen);
                next = alternate;
            } else {
                // No extra attempt. This is the slot the policy has already counted.
                if (!order().contains(chosen)) {
                    Log.w(TAG, "NO_COMPATIBLE_PLAYBACK_SOURCE");
                    return;
                }
                action = RecoveryPolicy.Action.REFRESH;
                Log.i(TAG, "BOUNDED_REFRESH_NO_ALTERNATE");
            }
        }
        applyClient(next);
        if (qaStall) qaForceStall = false;
        if (BuildConfig.QA) clearQaError();
        prefs.edit().putLong("last_recovery_time", System.currentTimeMillis())
            .putString("recovery_status", "retrying").putLong("last_recovery_position_ms", position).apply();
        Log.i(TAG, "RECOVER " + action + " " + next + " position_ms=" + position + " reason=" + reason);
        // The upstream reload API preserves video, playlist, position and playback speed.
        reload(id, position);
    }
}
