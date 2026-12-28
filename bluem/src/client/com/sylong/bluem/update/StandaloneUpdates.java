package com.sylong.bluem.update;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.util.Log;
import java.io.*;
import java.lang.ref.WeakReference;
import org.json.JSONObject;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/** Self-contained updater; no Manager, overlay permission, service or patching on the car. */
public final class StandaloneUpdates implements Application.ActivityLifecycleCallbacks {
    private static final String TAG = "BlueMUpdates";
    private static StandaloneUpdates instance;
    private static final Map<String, Boolean> installedSignerCache = new ConcurrentHashMap<>();
    private final Context app;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private WeakReference<Activity> current = new WeakReference<>(null);
    private boolean resumed;
    private boolean checkOnOpen = true;
    private volatile boolean busy, downloading;
    private volatile boolean manualCheck;
    private boolean installRequested, waitingForSourceReturn;
    private ApkTransfer activeTransfer;
    private long lastCheck, dismissedUntil, lastSuccessfulCheck = -1;
    private boolean playbackDeferred, automaticTransfer, pausedForMedia, userPaused;
    // Runs on the main looper only during an automatic transfer. Network I/O and
    // disconnect remain on the existing workers. Never snooze a playback deferral.
    private final Runnable observeTransfer = new Runnable() {
        @Override public void run() {
            if (!automaticTransfer || !downloading || activeTransfer == null || userPaused || pausedForMedia) return;
            if (UpdatePolicy.yieldDownload(automaticTransfer, downloading, userPaused, PlaybackRecovery.isPlaybackActive())) {
                pausedForMedia = true;
                ApkTransfer transfer = activeTransfer;
                workerCancel.execute(transfer::cancel);
                Log.i(TAG, "AUTO_DOWNLOAD_YIELDED_TO_PLAYBACK");
                return;
            }
            main.postDelayed(this, 1000);
        }
    };
    private long nextCheck;
    private boolean refreshPending, externalInFlight;
    private long rateTime, rateBytes;
    private double rate;
    // Only an unchanged, already-installed package can use a process-local comparison cache.
    // A staged APK and an installation receipt always get their own complete verification.
    private final Map<String, String> comparedPackages = new HashMap<>();
    private long nextRecommendation;
    private String installedDigest(PackageInfo info) throws Exception {
        File file = new File(info.applicationInfo.sourceDir);
        String key = info.packageName + "/" + info.getLongVersionCode() + "/" + info.lastUpdateTime
            + "/" + file.getAbsolutePath() + "/" + file.length() + "/" + file.lastModified();
        String hash = comparedPackages.get(key);
        if (hash == null) {
            hash = UpdatePolicy.hash(file);
            if (comparedPackages.size() >= 4) comparedPackages.clear();
            comparedPackages.put(key, hash);
        }
        return hash;
    }
    private String permissionNudge;
    private final Runnable pollResult = this::check;
    private final Runnable retryCheck = this::check;
    private int checkFailures;
    private enum Stage { IDLE, CHECKING, DOWNLOAD, VERIFY, PAUSED, READY, INSTALLING, CURRENT, RETRY }
    private Stage stage = Stage.IDLE;
    private String detail = "";
    private final DeviceChannel channel = DeviceChannel.detect(Build.MODEL, Build.DEVICE, Build.PRODUCT,
            Build.BOARD, Build.HARDWARE, Build.DISPLAY, Build.MANUFACTURER, Build.BRAND);
    private boolean holdUpgrade;
    private final UpdateHomeEntry entry = new UpdateHomeEntry();
    private final Runnable refreshEntry = new Runnable() {
        @Override public void run() {
            Activity a = activity();
            if (a == null || a instanceof SetupActivity) return;
            entry.update(a, homeStatus(), stage == Stage.READY || stage == Stage.RETRY && ready != null || suggestWebView());
            main.postDelayed(this, 1400);
        }
    };
    private int progressValue;
    private String progressLabel;
    private long progressBytes, progressTotal;
    private UpdatePolicy.Item ready;
    private UpdatePolicy.Release latest;

    public static synchronized void attach(Activity activity) {
        // The hook runs before onCreate's super call; only application-level registration is done here.
        try {
            if (instance == null) {
                instance = new StandaloneUpdates(activity.getApplicationContext());
                activity.getApplication().registerActivityLifecycleCallbacks(instance);
                try { PlaybackRecovery.prepare(activity.getApplicationContext()); }
                catch (RuntimeException | LinkageError unavailable) {
                    Log.w(TAG, "Playback recovery initialization deferred: " + unavailable.getClass().getSimpleName());
                }
            }
            StartupSupport.ensureService(activity);
        } catch (Throwable e) { Log.w(TAG, "Updater initialization unavailable: " + e.getClass().getSimpleName()); }
    }
    private StandaloneUpdates(Context context) {
        app = context;
        prefs = app.getSharedPreferences("bluem_updates", Context.MODE_PRIVATE);
        main.postDelayed(new Runnable() { public void run() { check(); main.postDelayed(this, 30000); } }, 30000);
        // Some head units associate with Wi-Fi seconds after the launcher starts.
        // Listen once per application process and keep the periodic fallback for restricted ROMs.
        try {
            android.net.ConnectivityManager cm = app.getSystemService(android.net.ConnectivityManager.class);
            if (cm != null) cm.registerDefaultNetworkCallback(new android.net.ConnectivityManager.NetworkCallback() {
                private boolean validated;
                @Override public void onLost(android.net.Network network) { validated = false; }
                @Override public void onCapabilitiesChanged(android.net.Network network, android.net.NetworkCapabilities caps) {
                    boolean online = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    if (online && !validated) main.postDelayed(() -> {
                        if (stage == Stage.RETRY && ready == null && !busy && !downloading && activity() != null) {
                            nextCheck = 0;
                            refreshPending = true;
                            check();
                        }
                    }, 900);
                    validated = online;
                }
            });
        } catch (RuntimeException restricted) { Log.i(TAG, "NETWORK_CALLBACK_UNAVAILABLE"); }
    }
    private Activity activity() {
        Activity a = current.get();
        return resumed && a != null && !a.isFinishing() && !a.isDestroyed() ? a : null;
    }
    private File directory() throws IOException {
        File dir = new File(app.getFilesDir(), "bluem-updates");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create update directory");
        return dir;
    }
    private File apkFile(UpdatePolicy.Item item) throws IOException { return new File(directory(), item.sha256 + ".apk"); }
    private byte[] certificate() throws IOException {
        try (InputStream in = app.getAssets().open("bluem-updates/release-cert.der")) { return UpdatePolicy.readLimited(in, 16384); }
    }
    private UpdatePolicy.Release cached() throws Exception {
        byte[] bytes, signature;
        try (InputStream in = new FileInputStream(new File(directory(), "release.json"))) { bytes = UpdatePolicy.readLimited(in, UpdatePolicy.MAX_MANIFEST); }
        try (InputStream in = new FileInputStream(new File(directory(), "release.sig"))) { signature = UpdatePolicy.readLimited(in, 8192); }
        UpdatePolicy.Release release=UpdatePolicy.verify(bytes, signature, certificate(), prefs.getLong("sequence", 0), BuildConfig.QA);
        if (!BuildConfig.QA) channel.verify(new JSONObject(new String(bytes, "UTF-8")), true);
        return release;
    }
    private void writePrivate(String name, byte[] value) throws IOException {
        File finalFile = new File(directory(), name);
        File tmp = new File(directory(), name + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(value); out.getFD().sync(); }
        if (!tmp.renameTo(finalFile)) throw new IOException("Cannot save update state");
    }
    private PackageInfo installed(String pkg) {
        try { return app.getPackageManager().getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES); }
        catch (PackageManager.NameNotFoundException e) { return null; }
    }
    private static boolean signedBy(PackageInfo info, String cert) throws Exception {
        if (info == null) return false;
        if (info.signingInfo != null) {
            android.content.pm.Signature[] signers = info.signingInfo.getApkContentsSigners();
            if (signers.length == 1 && cert.equals(UpdatePolicy.hex(MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray())))) return true;
        }
        if (info.applicationInfo == null || info.applicationInfo.sourceDir == null) return false;
        String key = info.packageName + "/" + info.getLongVersionCode() + "/" + info.lastUpdateTime + "/" + info.applicationInfo.sourceDir + "/" + cert;
        Boolean cached = installedSignerCache.get(key);
        if (cached != null) return cached;
        boolean verified = ApkTrust.signedBy(new File(info.applicationInfo.sourceDir), cert);
        installedSignerCache.put(key, verified);
        return verified;
    }
    private void verifyArchive(File file, UpdatePolicy.Item item) throws Exception {
        UpdatePolicy.require(file.length() == item.size && UpdatePolicy.hash(file).equals(item.sha256), "APK hash or size mismatch");
        PackageInfo archive = app.getPackageManager().getPackageArchiveInfo(file.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_META_DATA);
        UpdatePolicy.require(archive != null && item.pkg.equals(archive.packageName) && archive.getLongVersionCode() == item.code && item.versionName.equals(archive.versionName),
            "Wrong APK package or version");
        UpdatePolicy.require(ApkTrust.signedBy(file, item.cert), "Invalid APK signing block or untrusted certificate");
        Log.i(TAG, "APK_SIGNATURE_VERIFIED " + item.pkg);
        UpdatePolicy.require(archive.applicationInfo != null && archive.applicationInfo.minSdkVersion <= Build.VERSION.SDK_INT,
            "Incompatible APK SDK");
        if (UpdatePolicy.YOUTUBE.equals(item.pkg)) {
            Bundle metadata = archive.applicationInfo.metaData;
            Object value = metadata == null ? null : metadata.get("com.sylong.bluem.UPDATE_CLIENT_REVISION");
            int revision = value == null ? 0 : Integer.parseInt(String.valueOf(value));
            UpdatePolicy.require(UpdatePolicy.preservesRecovery(item.pkg, revision), "Update would remove playback compatibility repair");
            UpdatePolicy.require(UpdatePolicy.hasEmbeddedProfile(file), "Missing embedded performance profile");
        }
        UpdatePolicy.require(item.compatible(Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS), "Incompatible APK ABI");
        // PackageManager parses APK signing details; the platform installer verifies all signature blocks again.
        PackageInfo existing = installed(item.pkg);
        UpdatePolicy.require(existing == null || signedBy(existing, item.cert), "Installed package uses another signer");
        UpdatePolicy.require(existing == null || existing.getLongVersionCode() < item.code, "No upgrade available");
    }
    private UpdatePolicy.Release fetchRelease() throws Exception {
        // Vendor validation probes can fail while GitHub is reachable. HTTPS and the signed
        // channel remain authoritative, including on a newly connected network.
        UpdatePolicy.SignedRelease signed = UpdatePolicy.fetchSigned(BuildConfig.QA ? BuildConfig.CHANNEL_URL : channel.url(BuildConfig.CHANNEL_URL),
                certificate(), prefs.getLong("sequence", 0), BuildConfig.QA, manualCheck);
        byte[] bytes = signed.manifest, signature = signed.signature;
        UpdatePolicy.Release release = signed.release;
        holdUpgrade = !BuildConfig.QA && channel.held(new JSONObject(new String(bytes,"UTF-8")));
        Log.i(TAG,"DEVICE_CHANNEL " + channel.group + " " + channel.model + " held=" + holdUpgrade);
        if (!holdUpgrade) applyPlaybackPolicy(bytes);
        checkFailures = 0;
        writePrivate("release.json", bytes);
        writePrivate("release.sig", signature);
        prefs.edit().putLong("sequence", release.sequence).commit();
        return release;
    }

    private void waitForPlayback() {
        playbackDeferred = true;
        manualCheck = false;
        nextCheck = 0;
        prefs.edit().putString("update_status", "waiting_for_playback_idle").apply();
        display(Stage.IDLE, "播放結束後會自動繼續更新。");
        Log.i(TAG, "UPDATE_DEFERRED_ACTIVE_PLAYBACK");
    }
    private boolean recentAutomaticCheck() {
        return UpdatePolicy.recentAutomaticCheck(SystemClock.elapsedRealtime(), lastSuccessfulCheck,
            stage == Stage.CURRENT, manualCheck || playbackDeferred || externalInFlight,
            ready != null || InstallResultReceiver.pendingAction != null
                || !prefs.getString("ready_package", "").isEmpty());
    }
    private void check() {
        if (busy || downloading || activity() == null || externalInFlight) return;
        if (playbackDeferred) {
            if (!manualCheck && PlaybackRecovery.isPlaybackActive()) return;
            playbackDeferred = false;
            nextCheck = 0;
            refreshPending = true;
        }
        if (InstallResultReceiver.pendingAction != null && presentConfirmation()) return;
        if (prefs.getBoolean("install_receipt_unread", false)) prefs.edit().remove("install_receipt_unread").apply();
        if (SystemClock.elapsedRealtime() < nextCheck) return;
        final boolean refresh = refreshPending;
        refreshPending = false;
        lastCheck = SystemClock.elapsedRealtime();
        nextCheck = lastCheck + 30 * 60000L;
        busy = true;
        if (ready == null && stage != Stage.PAUSED) display(Stage.CHECKING, "");
        worker.execute(() -> {
            try {
                Log.i(TAG, "CHECK_STARTED " + (BuildConfig.QA ? "QA" : "PRODUCTION"));
                // A verified pending APK must remain usable after permission denial, cancellation or offline relaunch.
                String pending = prefs.getString("ready_package", "");
                UpdatePolicy.Release pendingRelease = null;
                if (!pending.isEmpty()) {
                    try { pendingRelease = cached(); }
                    catch (Exception invalidCache) {
                        // A corrupt/restored cache (or an explicit QA-to-production transition) must not block future checks.
                        prefs.edit().remove("ready_file").remove("ready_package").remove("waiting_permission")
                            .remove("installer_launched").remove("accepted_sequence").remove("external_install").commit();
                        Log.w(TAG, "PENDING_METADATA_REJECTED " + invalidCache.getClass().getSimpleName());
                    }
                }
                if (pendingRelease != null) {
                    UpdatePolicy.Release release = pendingRelease;
                    UpdatePolicy.Item item = null;
                    for (UpdatePolicy.Item it : release.items) if (it.pkg.equals(pending)) item = it;
                    UpdatePolicy.require(item != null, "Pending package missing from signed release");
                    PackageInfo present = installed(item.pkg);
                    int installResult = prefs.getInt("install_result", InstallResultReceiver.NO_RESULT);
                    if (present != null && present.getLongVersionCode() >= item.code && signedBy(present, item.cert)) {
                        String installedHash = present.getLongVersionCode() == item.code && present.applicationInfo != null
                            && present.applicationInfo.sourceDir != null
                            ? UpdatePolicy.hash(new File(present.applicationInfo.sourceDir)) : null;
                        UpdatePolicy.InstallReadback readback = UpdatePolicy.classifyInstallReadback(item,
                            present.getLongVersionCode(), present.versionName, true, installedHash);
                        SharedPreferences.Editor result = prefs.edit().remove("ready_file").remove("ready_package")
                            .remove("waiting_permission").remove("installer_launched").remove("install_session")
                            .remove("install_confirmation_pending").remove("install_result").remove("install_result_time")
                            .remove("install_retry_after").remove("install_receipt_unread").remove("external_install")
                            .remove("confirmation_shown").remove("install_started");
                        switch (readback) {
                            case VERIFIED:
                                result.putString("update_status", "install_verified")
                                    .putString("install_receipt", item.label + " " + item.versionName + "（版本碼 " + item.code + "）"
                                        + "\n\n已核對裝置上實際安裝的版本、簽章與 APK 檔案。");
                                Log.i(TAG, "INSTALL_VERIFIED " + item.pkg + " " + present.getLongVersionCode());
                                break;
                            case SUPERSEDED:
                                result.putString("update_status", "staged_update_superseded");
                                Log.i(TAG, "PENDING_SUPERSEDED " + item.pkg + " " + present.getLongVersionCode());
                                break;
                            case MISMATCH:
                                result.putString("update_status", "install_readback_mismatch");
                                Log.w(TAG, "INSTALL_READBACK_MISMATCH " + item.pkg + " " + present.getLongVersionCode());
                                break;
                        }
                        result.commit();
                        InstallResultReceiver.pendingAction = null;
                        apkFile(item).delete();
                        main.post(() -> {
                            busy = false; ready = null; latest = release; nextCheck = 0;
                            externalInFlight = false;
                            installRequested = false;
                            dismissedUntil = 0;
                            finishProgress();
                            if (readback == UpdatePolicy.InstallReadback.MISMATCH) {
                                display(Stage.RETRY, "系統目前是 " + present.versionName + "（版本碼 "
                                    + present.getLongVersionCode() + "），與本次下載的 APK 不同。");
                            } else main.post(this::check);
                        });
                        return;
                    } else {
                        long installTime = prefs.getLong(installResult == PackageInstaller.STATUS_SUCCESS
                            ? "install_result_time" : "install_started", 0);
                        long elapsed = System.currentTimeMillis() - installTime;
                        boolean withinResultGrace = elapsed >= 0 && elapsed < UpdatePolicy.INSTALL_RESULT_GRACE_MS;
                        boolean awaitingInstall = installResult == PackageInstaller.STATUS_SUCCESS && withinResultGrace;
                        int sessionId = prefs.getInt("install_session", -1);
                        if (installResult == InstallResultReceiver.NO_RESULT && sessionId >= 0
                                && InstallResultReceiver.pendingAction == null && !prefs.getBoolean("waiting_permission", false)) {
                            PackageInstaller.SessionInfo info =
                                app.getPackageManager().getPackageInstaller().getSessionInfo(sessionId);
                            boolean active = info != null && info.isActive();
                            boolean lost = UpdatePolicy.lostConfirmation(
                                prefs.getBoolean("install_confirmation_pending", false),
                                InstallResultReceiver.pendingAction != null, active,
                                prefs.getInt("confirmation_shown", -1) == sessionId, elapsed);
                            if (lost && prefs.getInt("install_session", -1) == sessionId) {
                                if (info != null) app.getPackageManager().getPackageInstaller().abandonSession(sessionId);
                                prefs.edit().remove("install_session").remove("install_confirmation_pending")
                                    .remove("installer_launched").remove("install_started").commit();
                                Log.i(TAG, "INSTALL_MISSING_ACTION_RECOVERED " + sessionId);
                            } else awaitingInstall = UpdatePolicy.awaitInstallSession(info != null, active, elapsed);
                        }
                        if (awaitingInstall && canInstallFromApp()) {
                            main.post(() -> {
                                busy = false;
                                if (withinResultGrace) {
                                    display(Stage.INSTALLING, installResult == PackageInstaller.STATUS_SUCCESS
                                        ? "正在核對已安裝的版本與簽章…" : "正在等待 Android 完成安裝…");
                                    pollInstallResult();
                                } else {
                                    finishProgress();
                                    nextCheck = SystemClock.elapsedRealtime() + 15000;
                                }
                            });
                            return;
                        }
                        // On a real reopen, never install a superseded cached file ahead of a new signed release.
                        if (refresh && sessionId < 0 && installResult == InstallResultReceiver.NO_RESULT
                                && !prefs.getBoolean("external_install", false)) {
                            UpdatePolicy.Release currentRelease = null;
                            try { currentRelease = fetchRelease(); }
                            catch (IOException unavailable) { Log.i(TAG, "USING_VERIFIED_OFFLINE_DOWNLOAD"); }
                            if (currentRelease != null) {
                                for (UpdatePolicy.Item newer : currentRelease.items) {
                                    if (!holdUpgrade && currentRelease.sequence == release.sequence
                                        && (!newer.pkg.equals(item.pkg) || newer.sha256.equals(item.sha256))) continue;
                                    prefs.edit().remove("ready_file").remove("ready_package")
                                        .remove("waiting_permission").remove("install_retry_after").commit();
                                    apkFile(item).delete();
                                    evaluate(currentRelease);
                                    return;
                                }
                            }
                        }
                        try { verifyArchive(apkFile(item), item); }
                        catch (Exception invalidApk) {
                            apkFile(item).delete();
                            prefs.edit().remove("ready_file").remove("ready_package").commit();
                            throw invalidApk;
                        }
                        UpdatePolicy.Item result = item;
                        main.post(() -> {
                            busy = false; latest = release; ready = result;
                            finishProgress();
                            if (activity() == null) return;
                            if (prefs.getBoolean("external_install", false)) {
                                prefs.edit().remove("external_install").apply();
                                snooze();
                                installRequested = false;
                                display(Stage.RETRY, "安裝尚未完成。檔案已保留，可直接重試。");
                                return;
                            }
                            if (installResult != InstallResultReceiver.NO_RESULT) {
                                prefs.edit().remove("install_result").remove("install_result_time").commit();
                                installRequested = false;
                                prefs.edit().putLong("install_retry_after", System.currentTimeMillis() + 3600000).apply();
                                display(Stage.RETRY, installResultMessage(installResult));
                                return;
                            }
                            installReady();
                        });
                        return;
                    }
                }
                evaluate(fetchRelease());
            } catch (Exception e) {
                Log.w(TAG, "CHECK_UNAVAILABLE " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
                main.post(() -> {
                    busy = false; finishProgress();
                    long[] retry = {4500, 15000, 30000, 60000, 300000, 900000, 3600000};
                    long delay = retry[Math.min(checkFailures++, retry.length - 1)];
                    nextCheck = SystemClock.elapsedRealtime() + delay;
                    main.removeCallbacks(retryCheck);
                    main.postDelayed(retryCheck, delay + 100);
                    prefs.edit().putString("update_status", "offline_or_retry_later").apply();
                    manualCheck = false;
                    display(Stage.RETRY, PlaybackRecovery.online(app)
                        ? "尚未取得可驗證的更新，會自動重試。若持續失敗，請檢查網路與日期。"
                        : "車機目前離線，連上網路後會自動重試。");
                });
            }
        });
    }
    static void onInstallerResult(int id, int status) {
        StandaloneUpdates value = instance;
        if (value == null) return;
        value.main.post(() -> {
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION && value.presentConfirmation()) return;
            value.nextCheck = 0;
            value.main.removeCallbacks(value.pollResult);
            value.main.postDelayed(value.pollResult, 300);
        });
    }

    private boolean interactive() {
        PowerManager power = app.getSystemService(PowerManager.class);
        KeyguardManager lock = app.getSystemService(KeyguardManager.class);
        return power != null && power.isInteractive() && (lock == null || !lock.isKeyguardLocked());
    }

    private boolean presentConfirmation() {
        Intent action = InstallResultReceiver.pendingAction;
        if (action == null) return false;
        int id = prefs.getInt("install_session", -1);
        if (id < 0 || prefs.getInt("confirmation_shown", -1) == id) return false;
        Activity a = activity();
        if (!UpdatePolicy.mayPresent(a != null, interactive(), PlaybackRecovery.isPlaybackActive(),
                SystemClock.elapsedRealtime() < dismissedUntil, false)) {
            nextCheck = SystemClock.elapsedRealtime() + 5000;
            return true;
        }
        InstallResultReceiver.pendingAction = null;
        installRequested = false;
        try {
            prefs.edit().putInt("confirmation_shown", id).remove("install_confirmation_pending")
                .putString("update_status", "awaiting_system_install_result").apply();
            display(Stage.INSTALLING, "請在 Android 確認安裝。");
            a.startActivity(action);
            Log.i(TAG, "INSTALL_CONFIRMATION_PRESENTED " + id);
            pollInstallResult();
        } catch (RuntimeException error) {
            InstallResultReceiver.pendingAction = action;
            prefs.edit().remove("confirmation_shown").putBoolean("install_confirmation_pending", true).apply();
            snooze();
            Log.w(TAG, "SYSTEM_CONFIRMATION_DEFERRED " + error.getClass().getSimpleName());
            display(Stage.RETRY, "無法開啟系統確認畫面。請按重試。");
        }
        return true;
    }

    public static void requestCheck() {
        StandaloneUpdates value = instance;
        if (value != null) value.main.post(() -> {
            value.nextCheck = Math.min(value.nextCheck, SystemClock.elapsedRealtime() + 3000);
            value.main.postDelayed(value::check, 3100);
        });
    }
    /** Replaces the upstream browser-and-exit download action. */
    public static void openMicroGUpdate(Activity a, String ignoredUrl) {
        openCenter(a);
    }

    static void openCenter(Activity a) {
        if (a.isFinishing() || a.isDestroyed() || a instanceof SetupActivity) return;
        try {
            a.startActivity(new Intent(a, SetupActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "UPDATE_CENTER_UNAVAILABLE " + unavailable.getClass().getSimpleName());
        }
    }
    /** One signed update feed owns both packages; do not show a second upstream prompt. */
    public static void checkMicroG(Activity a) {
        attach(a);
        StandaloneUpdates value = instance;
        if (value != null) value.main.postDelayed(() -> {
            if (value.busy || value.downloading || value.recentAutomaticCheck()
                    || value.stage == Stage.RETRY || value.stage == Stage.PAUSED) return;
            value.nextCheck = 0;
            value.check();
        }, 3100);
    }
    static void qaOpenMicroG() {
        StandaloneUpdates value = instance;
        if (BuildConfig.QA && value != null && value.activity() != null)
            StartupSupport.open(value.activity(), "https://github.com/MorpheApp/MicroG-RE/releases/latest");
    }
    private void manualCheck() {
        manualCheck = true; dismissedUntil = 0; refreshPending = true;
        if (downloading) return;
        prefs.edit().remove("install_retry_after").apply();
        nextCheck = 0; check();
    }
    private void applyPlaybackPolicy(byte[] signedBytes) throws Exception {
        JSONObject recovery = new JSONObject(new String(signedBytes, "UTF-8")).optJSONObject("playback");
        if (recovery == null || recovery.optInt("schema") != 1) return;
        long timeout = recovery.optLong("buffering_ms", 6000);
        UpdatePolicy.require(timeout >= 4000 && timeout <= 30000, "Invalid recovery timeout");
        org.json.JSONArray list = recovery.getJSONArray("clients");
        List<String> clients = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) {
            String item = list.getString(i);
            UpdatePolicy.require(ClientPolicy.ALLOWED.contains(item)
                && !clients.contains(item), "Invalid recovery client");
            clients.add(item);
        }
        UpdatePolicy.require(clients.size() >= 2 && clients.size() <= ClientPolicy.ALLOWED.size(), "Recovery clients missing");
        prefs.edit().putLong("buffering_ms", timeout).putString("playback_clients", String.join(",", clients)).apply();
        Log.i(TAG, "SIGNED_RECOVERY_POLICY_APPLIED");
    }
    private void compareOfficialRecommendation(UpdatePolicy.Release release) {
        try {
            UpdatePolicy.Recommendation official = UpdatePolicy.recommendedForChannel(
                UpdatePolicy.fetch(BuildConfig.UPSTREAM_URL, UpdatePolicy.MAX_UPSTREAM, BuildConfig.QA), Build.VERSION.SDK_INT);
            Log.i(TAG, "OFFICIAL_RECOMMENDED " + official.youtubeVersion + " PATCHES " + official.patchesVersion);
            if (!release.recommendation.matches(official)) {
                prefs.edit().putString("upstream_status", "new_stable_build_pending").apply();
            } else prefs.edit().remove("upstream_status").apply();
        } catch (Exception unavailable) {
            Log.i(TAG, "UPSTREAM_METADATA_UNAVAILABLE_USING_SIGNED_RELEASE");
        }
    }
    private void evaluate(UpdatePolicy.Release release) throws Exception {
        List<UpdatePolicy.Item> updates = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        String status = "up_to_date";
        for (UpdatePolicy.Item item : release.items) {
            PackageInfo present = installed(item.pkg);
            long code = present == null ? 0 : present.getLongVersionCode();
            boolean trusted = present == null || signedBy(present, item.cert);
            String hash = present != null && trusted && code == item.code
                ? installedDigest(present) : null;
            UpdatePolicy.InstalledState state = UpdatePolicy.installedState(item, release.clientRevision,
                code, trusted, Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS, hash);
            Log.i(TAG, "PACKAGE_STATE " + item.pkg + " installed=" + code + " channel=" + item.code + " " + state);
            switch (state) {
                case UPDATE: updates.add(item); break;
                case CURRENT: break;
                case LOCAL_NEWER:
                    notices.add(item.label + " 已安裝較新的版本（" + code + "），會保留目前版本。");
                    if (status.equals("up_to_date")) status = "local_version_ahead";
                    break;
                case HELD_RECOVERY:
                    notices.add(item.label + " 更新尚未包含目前的相容修復，會保留目前版本。");
                    status = "waiting_for_compatible_recovery_update"; break;
                case DIFFERENT_BUILD:
                    notices.add(item.label + " 版號相同，但檔案內容不同。會保留目前版本，等待版號更高的相容更新。");
                    status = "same_version_different_build"; break;
                case DIFFERENT_SIGNER:
                    notices.add(item.label + " 的安裝簽章與更新來源不同，無法直接覆蓋，資料會保留。");
                    status = "installed_signer_mismatch"; break;
                case INCOMPATIBLE:
                    notices.add(item.label + " 的新版不支援這台裝置的 Android 版本或處理器，會保留目前版本。");
                    status = "waiting_for_device_compatible_update"; break;
            }
        }
        final String evaluatedStatus = holdUpgrade ? "channel_held" : status;
        if (holdUpgrade) notices.add("此車機暫緩更新，繼續使用現有版本。");
        final String noticeText = String.join("\n\n", notices);
        PackageInfo installedYouTube = installed(UpdatePolicy.YOUTUBE);
        UpdatePolicy.Item service = release.items.get(0);
        UpdatePolicy.require(UpdatePolicy.service(service.pkg), "Missing companion");
        PackageInfo installedMicroG = installed(service.pkg);
        UpdatePolicy.Item nextUpdate = updates.isEmpty() ? null : updates.get(0);
        boolean serviceOK = installedMicroG != null && installedMicroG.applicationInfo != null
                && installedMicroG.applicationInfo.enabled && signedBy(installedMicroG, service.cert);
        boolean playerBlocked = false, serviceBlocked = false;
        for (UpdatePolicy.Item component : release.items) {
            PackageInfo found = installed(component.pkg);
            boolean bad = !component.compatible(Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS)
                    || !UpdatePolicy.preservesRecovery(component.pkg, release.clientRevision)
                    || (found != null && (!signedBy(found,component.cert) ||
                    (found.getLongVersionCode()==component.code && !component.sha256.equals(installedDigest(found)))));
            if (UpdatePolicy.YOUTUBE.equals(component.pkg)) playerBlocked=bad;
            else serviceBlocked=bad;
        }
        boolean setupOnly = installedMicroG == null && StartupSupport.companion().equals(service.pkg);
        if (holdUpgrade && !setupOnly) nextUpdate=null;
        if (playerBlocked && !setupOnly) nextUpdate=null;
        if (serviceBlocked) nextUpdate=null;
        if (nextUpdate != null && UpdatePolicy.YOUTUBE.equals(nextUpdate.pkg)
                && DeviceChannel.serviceFirst(installedMicroG!=null, serviceOK, !serviceBlocked, updates.contains(service))) {
            nextUpdate = updates.contains(service) ? service : null;
        }
        if (!serviceOK && installedMicroG != null) nextUpdate = null;
        final UpdatePolicy.Item candidate = nextUpdate;
        final String versionText = ("gt6".equals(channel.group) ? "賓士高通通道" : "一般車機通道") + "\n藍色 M  " + BuildConfig.YOUTUBE_VERSION + "   ·   "
            + (installedYouTube == null ? "未安裝" : installedYouTube.getLongVersionCode())
            + "\nMorphe  " + BuildConfig.PATCHES_VERSION
            + "     MicroG  " + (installedMicroG == null ? "未安裝" : installedMicroG.versionName);
        main.post(() -> {
            busy = false; latest = release; ready = null;
            if (candidate == null) {
                lastSuccessfulCheck = SystemClock.elapsedRealtime();
                prefs.edit().remove("accepted_sequence").putString("update_status", evaluatedStatus).apply();
                Log.i(TAG, "UPDATE_EVALUATED " + evaluatedStatus + " " + release.sequence);
                if (manualCheck || SystemClock.elapsedRealtime() >= nextRecommendation) {
                    nextRecommendation = SystemClock.elapsedRealtime() + 1800000L;
                    worker.execute(() -> compareOfficialRecommendation(release));
                }
                manualCheck = false;
                display(Stage.CURRENT, noticeText.isEmpty() ? versionText : versionText + "\n" + noticeText);
                return;
            }
            if (activity() == null) { nextCheck = 0; return; }
            if (PlaybackRecovery.isPlaybackActive()) {
                waitForPlayback();
                return;
            }
            if (!manualCheck && SystemClock.elapsedRealtime() < dismissedUntil) {
                nextCheck = dismissedUntil;
                if (stage != Stage.PAUSED) display(Stage.PAUSED, "");
                return;
            }
            Log.i(TAG, (manualCheck ? "MANUAL_UPDATE_DOWNLOAD " : "AUTO_UPDATE_DOWNLOAD ") + candidate.pkg + " " + candidate.code);
            download(candidate);
        });
    }
    private void snooze() {
        dismissedUntil = SystemClock.elapsedRealtime() + 3600000;
        nextCheck = dismissedUntil;
        prefs.edit().putLong("install_retry_after", System.currentTimeMillis() + 3600000).apply();
    }

    private boolean canInstallFromApp() {
        try { return app.getPackageManager().canRequestPackageInstalls(); }
        catch (RuntimeException unavailable) { Log.w(TAG, "INSTALL_SOURCE_UNAVAILABLE"); return false; }
    }

    private void display(Stage next, String description) {
        stage = next;
        detail = description;
        renderCenter();
    }

    private boolean allowWebViewCheck() {
        return ready == null && !downloading && !externalInFlight && !busy && !installRequested && prefs.getInt("install_session", -1) < 0
                && (stage == Stage.CURRENT || stage == Stage.RETRY || stage == Stage.IDLE);
    }
    private boolean suggestWebView() {
        // UpdateHomeEntry already removes its view during playback.
        return WebViewAdvice.suggest(StreamRuntime.advice(), allowWebViewCheck(), false);
    }

    private String homeStatus() {
        if (suggestWebView()) return "檢查播放";
        switch (stage) {
            case DOWNLOAD: return "下載 " + progressValue + "%";
            case VERIFY: return "正在驗證";
            case INSTALLING: return "正在安裝";
            case READY: return "更新已就緒";
            case PAUSED: return "繼續下載";
            case RETRY: return ready != null ? "繼續安裝" : "更新中心";
            default: return "更新中心";
        }
    }

    private void renderCenter() {
        Activity a = activity();
        if (a == null) return;
        if (!(a instanceof SetupActivity)) {
            entry.update(a, homeStatus(), stage == Stage.READY || stage == Stage.RETRY && ready != null || suggestWebView());
            return;
        }
        SetupActivity center = (SetupActivity) a;
        String title, message = detail, firstLabel = "", secondLabel = "返回";
        Runnable first = null, second = center::finish;
        int percent = -1;
        switch (stage) {
            case CHECKING:
                title = "正在檢查更新";
                message = "正在比對藍色 M 與 MicroG 的正式版本。";
                break;
            case DOWNLOAD:
                title = "正在下載 " + progressLabel;
                message = automaticTransfer ? "播放影片時會暫停自動下載，閒置後繼續。" : "下載完成後會自動驗證，並在閒置時開啟安裝畫面。";
                percent = progressValue;
                firstLabel = "背景下載";
                first = center::finish;
                secondLabel = "暫停下載";
                second = this::cancelDownload;
                break;
            case VERIFY:
                title = "正在驗證檔案";
                message = "正在核對版本、檔案與簽章，無須重新下載。";
                percent = 100;
                break;
            case PAUSED:
                title = "下載已暫停";
                message = "已保留下載進度。";
                percent = progressValue;
                firstLabel = "繼續下載";
                first = this::manualCheck;
                break;
            case READY:
                title = "已準備安裝";
                boolean permitted = canInstallFromApp();
                if (ready != null) {
                    message = ready.label + " " + ready.versionName
                        + (UpdatePolicy.YOUTUBE.equals(ready.pkg) ? "  ·  " + ready.code : "");
                    if (!permitted) message += "\n請先在 Android 允許藍色 M 安裝更新。";
                    else if (InstallResultReceiver.pendingAction != null) message += "\n請完成 Android 的安裝確認。";
                    if (UpdatePolicy.YOUTUBE.equals(ready.pkg)) {
                        message += "\n安裝完成後，點「開啟」回到藍色 M。";
                    }
                }
                firstLabel = permitted ? (center.isFirstRun() ? "安裝 MicroG" : "安裝新版") : "允許安裝";
                first = permitted ? this::requestInstall : this::allowInstallation;
                secondLabel = "稍後";
                second = () -> { snooze(); center.finish(); };
                break;
            case INSTALLING:
                title = "正在安裝更新";
                break;
            case CURRENT:
                title = "up_to_date".equals(prefs.getString("update_status", "")) ? "已是最新版本" : "更新檢查完成";
                firstLabel = "重新檢查";
                first = this::manualCheck;
                if (center.isFirstRun() && installed(StartupSupport.companion()) != null && !StartupSupport.hasService(a)) {
                    title = "啟用 MicroG";
                    message = "請在系統設定啟用服務，接著就能開啟藍色 M。";
                    firstLabel = "服務設定";
                    first = () -> StartupSupport.openAppSettings(center);
                }
                break;
            case RETRY:
                title = "更新暫未完成";
                firstLabel = "重試";
                first = ready == null ? this::manualCheck : this::requestInstall;
                break;
            default:
                title = center.isFirstRun() ? "準備 MicroG" : "檢查藍色 M 版本";
                if (message.isEmpty()) message = center.isFirstRun() ? "安裝服務後即可開啟藍色 M。" : "自動檢查並下載正式版。";
                firstLabel = "檢查更新";
                first = this::manualCheck;
                break;
        }
        center.setRuntimeVisible(allowWebViewCheck());
        center.render(title, message, percent, progressBytes, progressTotal,
            stage == Stage.DOWNLOAD ? rate : 0, firstLabel, first, secondLabel, second);
    }

    private void cancelDownload() {
        ApkTransfer transfer = activeTransfer;
        if (transfer != null) {
            userPaused = true;
            workerCancel.execute(transfer::cancel);
        }
    }

    private final ExecutorService workerCancel = Executors.newSingleThreadExecutor();

    private void download(UpdatePolicy.Item item) {
        if (downloading || activity() == null) return;
        prefs.edit().remove("install_retry_after").apply();
        ApkTransfer transfer = new ApkTransfer(item.url, item.size, BuildConfig.QA);
        activeTransfer = transfer;
        downloading = true;
        automaticTransfer = !manualCheck;
        pausedForMedia = false; userPaused = false;
        if (automaticTransfer) main.postDelayed(observeTransfer, 500);
        progressLabel = item.label;
        progressValue = 0;
        rateTime = rateBytes = 0;
        rate = 0;
        progressBytes = 0;
        progressTotal = item.size;
        display(Stage.DOWNLOAD, "");
        worker.execute(() -> {
            try {
                File target = apkFile(item);
                if (target.isFile()) {
                    try { verifyArchive(target, item); }
                    catch (SecurityException rejected) {
                        ApkTransfer.discard(target);
                    }
                }
                if (!target.isFile()) {
                    File temp = new File(directory(), item.sha256 + ".part");
                    long reserved = temp.exists() ? 64L * 1024 * 1024 : item.size + 64L * 1024 * 1024;
                    if (directory().getUsableSpace() <= reserved) throw new IOException("Insufficient storage");
                    try {
                        long began = SystemClock.elapsedRealtime();
                        int[] lastPercent = {-1};
                        String mode = transfer.download(temp, bytes -> {
                            int percent = (int) (bytes * 100 / item.size);
                            if (percent == lastPercent[0]) return;
                            lastPercent[0] = percent;
                            main.post(() -> {
                                if (activeTransfer != transfer) return;
                                long now = SystemClock.elapsedRealtime();
                                if (rateTime == 0 || bytes < rateBytes) {
                                    rateTime = now; rateBytes = bytes; rate = 0;
                                } else if (now - rateTime >= 450) {
                                    // Count all ranges completed in the same burst. Exclude bytes restored from disk.
                                    rate = (bytes - rateBytes) * 1000.0 / (now - rateTime);
                                }
                                progressValue = percent;
                                progressBytes = bytes;
                                renderCenter();
                            });
                        });
                        Log.i(TAG, "APK_TRANSFER " + item.pkg + " mode=" + mode + " bytes=" + item.size
                            + " elapsed_ms=" + (SystemClock.elapsedRealtime() - began));
                        main.post(() -> display(Stage.VERIFY, ""));
                        verifyArchive(temp, item);
                        if (transfer.isCancelled()) throw new InterruptedIOException("Paused");
                        if (!temp.renameTo(target)) throw new IOException("Cannot save APK");
                        ApkTransfer.discard(temp);
                    } catch (SecurityException rejected) {
                        ApkTransfer.discard(temp);
                        throw rejected;
                    }
                }
                if (transfer.isCancelled()) throw new InterruptedIOException("Paused");
                prefs.edit().putString("ready_package", item.pkg).putString("ready_file", target.getName())
                    .remove("installer_launched").remove("waiting_permission").remove("external_install")
                    .remove("confirmation_shown").commit();
                Log.i(TAG, "APK_VERIFIED " + item.pkg + " " + item.code);
                main.post(() -> { finishProgress(); ready = item; nextCheck = 0; installReady(); });
            } catch (Exception e) {
                Log.w(TAG, "DOWNLOAD_FAILED " + e.getClass().getSimpleName() + ": " + e.getMessage());
                prefs.edit().remove("accepted_sequence").commit();
                main.post(() -> {
                    boolean yielded = pausedForMedia && !userPaused && !(e instanceof SecurityException);
                    finishProgress();
                    if (yielded) { waitForPlayback(); return; }
                    nextCheck = SystemClock.elapsedRealtime() + 60000;
                    prefs.edit().putString("update_status", "download_retry_later").apply();
                    manualCheck = false;
                    if (transfer.isCancelled()) { snooze(); display(Stage.PAUSED, ""); return; }
                    String reason = !PlaybackRecovery.online(app) ? "網路已中斷，連上網路後會自動重試。" :
                        e.getMessage() != null && e.getMessage().contains("Insufficient storage") ? "儲存空間不足，請騰出空間後重試。" :
                        e instanceof SecurityException ? "檔案未通過安全驗證，請重新下載。" : "下載未完成，可按重試繼續。";
                    display(Stage.RETRY, reason);
                });
            }
        });
    }

    private void finishProgress() {
        main.removeCallbacks(observeTransfer);
        automaticTransfer = false;
        pausedForMedia = false; userPaused = false;
        downloading = false;
        activeTransfer = null;
    }

    private void allowInstallation() {
        Activity a = activity();
        if (!(a instanceof SetupActivity) || ready == null) return;
        waitingForSourceReturn = true;
        openInstallSourceSettings(a);
    }

    private void requestInstall() {
        if (!(activity() instanceof SetupActivity) || ready == null) return;
        if (!canInstallFromApp()) { allowInstallation(); return; }
        installRequested = true;
        dismissedUntil = 0;
        prefs.edit().remove("install_retry_after").apply();
        installReady();
    }

    private void openInstallSourceSettings(Activity a) {
        if (activity() != a) return;
        try {
            a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + app.getPackageName())));
        } catch (RuntimeException unavailable) {
            waitingForSourceReturn = false;
            display(Stage.RETRY, "請從 Android 設定允許藍色 M 安裝應用程式。已下載的檔案可繼續使用。");
        }
    }

    private void installReady() {
        Activity a = activity();
        Log.i(TAG, "INSTALL_GATE foreground=" + (a != null) + " ready=" + (ready != null)
            + " busy=" + busy + " playback=" + PlaybackRecovery.isPlaybackActive());
        if (ready == null || busy || downloading || externalInFlight) return;
        if (!ready.pkg.equals(prefs.getString("ready_package", ""))
                || !(ready.sha256 + ".apk").equals(prefs.getString("ready_file", ""))) {
            ready = null; nextCheck = 0; main.post(this::check); return;
        }
        display(Stage.READY, "");
        if (a == null) return;
        boolean requestedByUser = installRequested && a instanceof SetupActivity;
        manualCheck = false;
        if (!UpdatePolicy.mayPresent(a != null, interactive(), PlaybackRecovery.isPlaybackActive(), false, false)) {
            nextCheck = SystemClock.elapsedRealtime() + 10000;
            prefs.edit().putString("update_status", "waiting_for_playback_idle").apply();
            return;
        }
        long remaining = prefs.getLong("install_retry_after", 0) - System.currentTimeMillis();
        if (remaining > 0 && remaining <= 3600000L) {
            nextCheck = SystemClock.elapsedRealtime() + remaining;
            return;
        }
        UpdatePolicy.InstallSourceAction source = UpdatePolicy.installSourceAction(canInstallFromApp(), requestedByUser);
        if (source != UpdatePolicy.InstallSourceAction.INSTALL) {
            finishProgress();
            nextCheck = SystemClock.elapsedRealtime() + 60000;
            if (!prefs.getBoolean("waiting_permission", false)) {
                prefs.edit().putBoolean("waiting_permission", true)
                    .putString("update_status", "system_permission_required").apply();
                Log.i(TAG, "INSTALL_WAITING_FOR_SOURCE " + ready.pkg + " " + ready.code);
            }
            if (!(a instanceof SetupActivity) && !ready.sha256.equals(permissionNudge)) {
                permissionNudge = ready.sha256;
                openCenter(a); // Explain once; only a deliberate button press opens Settings.
            }
            return;
        }
        prefs.edit().remove("waiting_permission").apply();
        if (presentConfirmation()) return;
        int prior = prefs.getInt("install_session", -1);
        if (prior >= 0) {
            PackageInstaller installer = app.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionInfo info;
            try { info = installer.getSessionInfo(prior); }
            catch (RuntimeException unavailable) {
                display(Stage.RETRY, "暫時無法查詢系統安裝進度，請稍後再試。");
                nextCheck = SystemClock.elapsedRealtime() + 15000;
                return;
            }
            long elapsed = System.currentTimeMillis() - prefs.getLong("install_started", 0);
            nextCheck = SystemClock.elapsedRealtime() + 15000;
            // Android owns the sealed session and delivers the final result after confirmation.
            if (UpdatePolicy.awaitInstallSession(info != null, info != null && info.isActive(), elapsed)) return;
            if (info != null) {
                try {
                    installer.abandonSession(prior);
                    if (installer.getSessionInfo(prior) != null) return;
                }
                catch (RuntimeException e) {
                    Log.w(TAG, "INSTALL_SESSION_CLEANUP_RETRY " + e.getClass().getSimpleName());
                    return;
                }
            }
            prefs.edit().remove("install_session").remove("install_started").remove("installer_launched")
                .remove("install_confirmation_pending").apply();
            Log.i(TAG, "INSTALL_SESSION_RECHECK " + prior);
            nextCheck = 0;
            main.post(this::check);
            return;
        }
        UpdatePolicy.Item item = ready;
        if (prefs.getBoolean("external_install", false)) return;
        Intent system = SystemInstaller.forUpdate(a, item);
        if (system != null) {
            // The private provider can expose only ready_file, set AFTER archive verification.
            externalInFlight = true;
            installRequested = false;
            try {
                prefs.edit().putBoolean("external_install", true)
                    .putString("update_status", "system_installer_open").apply();
                boolean self = UpdatePolicy.YOUTUBE.equals(item.pkg);
                display(Stage.INSTALLING, self ? "確認安裝後，點「開啟」回到藍色 M。"
                        : "MicroG 更新後請點「完成」，再回到藍色 M。");
                a.startActivity(system);
                Log.i(TAG, (self ? "SELF_INSTALLER_PRESENTED " : "COMPANION_INSTALLER_PRESENTED ") + item.code);
                return;
            } catch (RuntimeException error) {
                externalInFlight = false;
                prefs.edit().remove("external_install").apply();
                Log.w(TAG, "SYSTEM_INSTALLER_FALLBACK " + error.getClass().getSimpleName());
            }
        }
        display(Stage.INSTALLING, "正在準備 " + item.label + "，請稍候。");
        busy = true;
        worker.execute(() -> {
            int sessionId = -1;
            try {
                verifyArchive(apkFile(item), item);
                PackageInstaller installer = app.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(item.pkg); params.setSize(item.size);
                if (Build.VERSION.SDK_INT >= 31) {
                    params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                }
                sessionId = installer.createSession(params);
                try (PackageInstaller.Session session = installer.openSession(sessionId);
                     InputStream in = new FileInputStream(apkFile(item));
                     OutputStream out = session.openWrite("base.apk", 0, item.size)) {
                    byte[] buffer = new byte[131072];
                    for (int n; (n = in.read(buffer)) != -1;) out.write(buffer, 0, n);
                    session.fsync(out);
                }
                int committedId = sessionId;
                main.post(() -> {
                    busy = false;
                    if (activity() == null || requestedByUser && activity() != a || !interactive()
                            || !canInstallFromApp() || PlaybackRecovery.isPlaybackActive()) {
                        finishProgress();
                        try { installer.abandonSession(committedId); } catch (RuntimeException ignored) { }
                        nextCheck = SystemClock.elapsedRealtime() + 60000;
                        display(Stage.READY, "");
                        return;
                    }
                    try (PackageInstaller.Session session = installer.openSession(committedId)) {
                        prefs.edit().putInt("install_session", committedId).putBoolean("installer_launched", true)
                            .remove("confirmation_shown").putBoolean("install_confirmation_pending", false)
                            .remove("install_result").remove("install_result_time")
                            .putLong("install_started", System.currentTimeMillis()).putString("update_status", "installing").commit();
                        session.commit(installCallback(committedId).getIntentSender());
                        Log.i(TAG, "INSTALL_SESSION_COMMITTED " + item.pkg + " " + item.code);
                        display(Stage.INSTALLING, "正在等待 Android 完成安裝。");
                        pollInstallResult();
                    } catch (Exception e) {
                        try { installer.abandonSession(committedId); } catch (RuntimeException ignored) { }
                        prefs.edit().remove("install_session").putString("update_status", "install_retry_later").apply();
                        finishProgress();
                        installRequested = false;
                        Log.w(TAG, "INSTALL_COMMIT_RETRY " + e.getClass().getSimpleName());
                        display(Stage.RETRY, "Android 暫時無法開始安裝。可用已下載的檔案重試。");
                    }
                });
            } catch (Exception e) {
                if (sessionId >= 0) try { app.getPackageManager().getPackageInstaller().abandonSession(sessionId); } catch (RuntimeException ignored) { }
                Log.w(TAG, "INSTALL_REJECTED " + e.getClass().getSimpleName());
                main.post(() -> {
                    finishProgress(); busy = false; nextCheck = 0;
                    installRequested = false;
                    PackageInfo currentPackage = installed(item.pkg);
                    if (currentPackage != null && currentPackage.getLongVersionCode() >= item.code) {
                        check();
                    } else display(Stage.RETRY, "請確認 Android 安裝權限和可用空間後重試。");
                });
            }
        });
    }
    private void pollInstallResult() {
        nextCheck = SystemClock.elapsedRealtime() + 3000;
        main.removeCallbacks(pollResult);
        main.postDelayed(pollResult, 3200);
    }
    private static String installResultMessage(int status) {
        switch (status) {
            case PackageInstaller.STATUS_SUCCESS:
                return "Android 已回報完成，藍色 M 尚未在裝置上核對到預期的已安裝版本。回到這裡重新確認。";
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                return "安裝已取消或中斷。按「重試」可再次開啟 Android 安裝畫面。";
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                return "Android 阻擋了安裝。請查看系統提示和藍色 M 的安裝權限，再重試。";
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                return "裝置空間不足。釋出空間後按「重試」。";
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                return "Android 偵測到版本或簽章衝突。請先確認裝置上的版本。";
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                return "Android 判定這個 APK 與裝置不相容。請核對裝置和版本。";
            default:
                return "Android 未能完成這次安裝。按「重試」可繼續使用已下載的更新。";
        }
    }
    private PendingIntent installCallback(int sessionId) {
        Intent result = new Intent(app, InstallResultReceiver.class).setAction("com.sylong.bluem.INSTALL_RESULT");
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
        return PendingIntent.getBroadcast(app, sessionId, result, flags);
    }
    @Override public void onActivityResumed(Activity a) {
        if (!PlaybackSignals.watchActivity(a.getClass().getName()) && !(a instanceof SetupActivity)) return;
        StartupProfile.schedule(app);
        current = new WeakReference<>(a); resumed = true;
        Log.i(TAG, "WATCH_ACTIVITY_RESUMED " + a.getClass().getSimpleName());
        if (!(a instanceof SetupActivity)) PlaybackRecovery.resume(a);
        boolean launch = (checkOnOpen || !(a instanceof SetupActivity)) && !recentAutomaticCheck();
        if (externalInFlight) {
            externalInFlight = false;
            nextCheck = 0; // A cancelled system UI must never automatically open in a loop.
        }
        if (launch) refreshPending = true;
        checkOnOpen = false;
        if (launch || !prefs.getString("ready_package", "").isEmpty()) nextCheck = 0;
        if (a instanceof SetupActivity && waitingForSourceReturn) {
            waitingForSourceReturn = false;
            if (canInstallFromApp() && ready != null) requestInstall();
        }
        main.removeCallbacks(refreshEntry);
        if (!(a instanceof SetupActivity)) main.post(refreshEntry);
        renderCenter();
        if (!downloading && !busy && !externalInFlight) check();
    }
    @Override public void onActivityPaused(Activity a) {
        if (current.get() == a) {
            resumed = false;
            manualCheck = false;
            installRequested = false;
            main.removeCallbacks(refreshEntry);
            entry.clear();
        }
        PlaybackRecovery.pause(a);
    }
    @Override public void onActivityDestroyed(Activity a) {
        if (current.get() == a) {
            main.removeCallbacks(refreshEntry);
            entry.clear();
            current.clear(); resumed = false;
        }
    }
    @Override public void onActivityCreated(Activity a, Bundle b) {}
    @Override public void onActivityStarted(Activity a) {}
    @Override public void onActivityStopped(Activity a) {
        if (current.get() == a && !resumed) checkOnOpen = true;
    }
    @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
}
