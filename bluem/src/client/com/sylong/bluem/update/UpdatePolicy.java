package com.sylong.bluem.update;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.util.*;

/** Signed release policy. No Android UI or installer dependencies. */
public final class UpdatePolicy {
    public static final String YOUTUBE = "app.morphe.android.youtube";
    public static final String MICROG = "app.revanced.android.gms";
    public static final String YOUTUBE_CERT = "7cee829c140e3ba32767e541e98d99a87214b80c7b3095692549131a2d6ebf02";
    public static final String MODERN = "app.morphe.android.gms";
    public static boolean service(String name) { return MICROG.equals(name) || MODERN.equals(name); }
    public static final String MICROG_CERT = "0b6c9515afb195fac59601696ba0a7907a0b217ccf720b43148427ccf64343e7";
    public static final String CHANNEL = "blue-m-stable";
    public static final int MAX_MANIFEST = 131072;
    public static final int MAX_UPSTREAM = 2 * 1024 * 1024;
    public static final String POLICY = "morphe-recommended-stable";
    public static final int MIN_RECOVERY_REVISION = 17;
    public static boolean preservesRecovery(String pkg, int revision) {
        return service(pkg) || (YOUTUBE.equals(pkg) && revision >= MIN_RECOVERY_REVISION);
    }

    /** Called only for a verified Blue M update, on the existing download worker. */
    public static boolean hasEmbeddedProfile(File file) throws IOException {
        try (java.util.zip.ZipFile apk = new java.util.zip.ZipFile(file)) {
            for (String name : new String[]{"assets/dexopt/baseline.prof", "assets/dexopt/baseline.profm",
                                            "assets/art-profile/baseline.prof"}) {
                java.util.zip.ZipEntry part = apk.getEntry(name);
                if (part == null || part.getMethod() != java.util.zip.ZipEntry.STORED ||
                        part.getSize() < 18 || part.getSize() > 1_500_000) return false;
                try (DataInputStream stream = new DataInputStream(apk.getInputStream(part))) {
                    if (stream.readInt() != (name.endsWith(".profm") ? 0x70726d00 : 0x70726f00))
                        return false; // prm\0 for metadata, pro\0 for profiles
                }
            }
            return true;
        }
    }

    public enum InstalledState { UPDATE, CURRENT, LOCAL_NEWER, DIFFERENT_BUILD, DIFFERENT_SIGNER, INCOMPATIBLE, HELD_RECOVERY }

    /** Classify exact installed artifacts, including same-code local repairs. */
    public static InstalledState installedState(Item item, int revision, long installedCode,
            boolean trustedSigner, int sdk, String[] abis, String installedHash) {
        if (installedCode > 0 && !trustedSigner) return InstalledState.DIFFERENT_SIGNER;
        if (installedCode > item.code) return InstalledState.LOCAL_NEWER;
        if (!item.compatible(sdk, abis)) return InstalledState.INCOMPATIBLE;
        if (!preservesRecovery(item.pkg, revision)) return InstalledState.HELD_RECOVERY;
        if (installedCode < item.code) return InstalledState.UPDATE;
        return item.sha256.equals(installedHash) ? InstalledState.CURRENT : InstalledState.DIFFERENT_BUILD;
    }

    /** A system callback is not enough. Match the installed artifact to the verified download. */
    public static boolean matchesInstalledArtifact(Item item, long code, String versionName,
            boolean trustedSigner, String installedHash) {
        return trustedSigner && code == item.code && item.versionName.equals(versionName)
                && item.sha256.equals(installedHash);
    }

    static final long INSTALL_RESULT_GRACE_MS = 45_000L;

    public static boolean awaitInstallSession(boolean exists, boolean active, long elapsedMs) {
        long limit = exists ? 3_600_000L : INSTALL_RESULT_GRACE_MS;
        return active || (elapsedMs >= 0 && elapsedMs < limit);
    }

    // Only duplicate automatic checks on a recent, successful foreground visit
    // may be coalesced. Installer readback, network recovery and user requests win.
    public static boolean recentAutomaticCheck(long now, long lastSuccess, boolean current,
            boolean urgent, boolean pending) {
        return current && !urgent && !pending && lastSuccess >= 0 && now >= lastSuccess
            && now - lastSuccess < 30000;
    }
    public static boolean yieldDownload(boolean automatic, boolean downloading,
            boolean userPaused, boolean activeMedia) {
        return automatic && downloading && !userPaused && activeMedia;
    }
    /** Open the installer only while a real foreground screen owns the request. */
    public static boolean mayPresent(boolean resumed, boolean interactive, boolean playing,
            boolean deferred, boolean alreadyPresented) {
        return resumed && interactive && !playing && !deferred && !alreadyPresented;
    }

    public static boolean isCurrentCallback(int expected, int received, int shown, boolean pending) {
        return expected >= 0 && received == expected && (!pending || received != shown);
    }

    /** An interrupted confirmation can be discarded only before it was ever presented. */
    public static boolean lostConfirmation(boolean waiting, boolean hasIntent, boolean active,
            boolean shown, long elapsed) {
        return waiting && !hasIntent && !active && !shown && elapsed >= 8000;
    }

    public enum InstallSourceAction { INSTALL, WAIT, EXPLAIN }

    /** Android authorizes the install source. Only an explicit request should offer Settings. */
    public static InstallSourceAction installSourceAction(boolean authorized, boolean requestedByUser) {
        if (authorized) return InstallSourceAction.INSTALL;
        return requestedByUser ? InstallSourceAction.EXPLAIN : InstallSourceAction.WAIT;
    }

    public enum InstallReadback { VERIFIED, SUPERSEDED, MISMATCH }

    public static InstallReadback classifyInstallReadback(Item item, long code, String versionName,
            boolean trustedSigner, String installedHash) {
        if (trustedSigner && code > item.code) return InstallReadback.SUPERSEDED;
        return matchesInstalledArtifact(item, code, versionName, trustedSigner, installedHash)
                ? InstallReadback.VERIFIED : InstallReadback.MISMATCH;
    }

    public static final class Recommendation {
        public final String patchesVersion, youtubeVersion;
        public Recommendation(String patches, String youtube) {
            require(stableVersion(patches) && stableVersion(youtube), "Stable versions required");
            patchesVersion = patches; youtubeVersion = youtube;
        }
        public boolean matches(Recommendation other) {
            return patchesVersion.equals(other.patchesVersion) && youtubeVersion.equals(other.youtubeVersion);
        }
    }
    private static boolean stableVersion(String value) {
        return value != null && value.matches("[0-9]+(?:\\.[0-9]+){1,3}");
    }
    private static int compareVersions(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long l = i < x.length ? Long.parseLong(x[i]) : 0;
            long r = i < y.length ? Long.parseLong(y[i]) : 0;
            if (l != r) return Long.compare(l, r);
        }
        return 0;
    }
    /** The shared channel keeps the same Android 9 floor as cloud.recommended(). */
    public static Recommendation recommendedForChannel(byte[] bytes, int deviceSdk) throws Exception {
        return recommended(bytes, Math.min(deviceSdk, 28));
    }
    public static Recommendation recommended(byte[] bytes, int sdk) throws Exception {
        require(bytes.length > 0 && bytes.length <= MAX_UPSTREAM, "Upstream metadata size");
        JSONObject root = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        String patchesVersion = root.getString("version");
        require(stableVersion(patchesVersion), "Pre-release patches excluded");
        Map<String, Integer> counts = new HashMap<>();
        JSONArray patches = root.getJSONArray("patches");
        for (int i = 0; i < patches.length(); i++) {
            JSONObject patch = patches.getJSONObject(i);
            if (!Boolean.TRUE.equals(patch.opt("default"))) continue;
            JSONArray packages = patch.optJSONArray("compatiblePackages");
            if (packages == null) continue;
            for (int j = 0; j < packages.length(); j++) {
                JSONObject pkg = packages.getJSONObject(j);
                if (!"com.google.android.youtube".equals(pkg.optString("packageName"))) continue;
                JSONArray targets = pkg.optJSONArray("targets");
                if (targets == null) continue;
                Set<String> counted = new HashSet<>();
                for (int k = 0; k < targets.length(); k++) {
                    JSONObject target = targets.getJSONObject(k);
                    if (!Boolean.FALSE.equals(target.opt("isExperimental"))) continue;
                    String v = target.optString("version");
                    if (!stableVersion(v) || target.optInt("minSdk", Integer.MAX_VALUE) > sdk) continue;
                    if (counted.add(v)) counts.put(v, counts.getOrDefault(v, 0) + 1);
                }
            }
        }
        String best = null; int count = 0;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > count || (entry.getValue() == count && (best == null || compareVersions(entry.getKey(), best) > 0))) {
                best = entry.getKey(); count = entry.getValue();
            }
        }
        require(best != null, "No stable recommended YouTube target");
        return new Recommendation(patchesVersion, best);
    }

    public static final class Item {
        public final String pkg, versionName, url, sha256, cert, label;
        public final long code, size;
        public final int minSdk;
        public final Set<String> abis = new HashSet<>();
        Item(JSONObject j, boolean qa) throws Exception {
            pkg = j.getString("package");
            cert = j.getString("signer_sha256");
            require((YOUTUBE.equals(pkg) && YOUTUBE_CERT.equals(cert)) ||
                (service(pkg) && MICROG_CERT.equals(cert)), "Untrusted package or signer");
            label = YOUTUBE.equals(pkg) ? "藍色 M" : "MicroG";
            code = j.getLong("version_code");
            require(code > 0 && code <= Integer.MAX_VALUE, "Bad version code");
            versionName = j.getString("version_name");
            require(versionName.length() > 0 && versionName.length() <= 100, "Bad version name");
            size = j.getLong("size");
            require(size > 0 && size <= 600L * 1024 * 1024, "Bad APK size");
            sha256 = j.getString("sha256");
            require(sha256.matches("[0-9a-f]{64}"), "Bad hash");
            minSdk = j.getInt("min_sdk");
            require(minSdk >= 21 && minSdk < 100, "Bad minSdk");
            JSONArray arr = j.getJSONArray("abis");
            for (int i = 0; i < arr.length(); i++) {
                String abi = arr.getString(i);
                require(Arrays.asList("arm64-v8a", "armeabi-v7a", "x86", "x86_64").contains(abi), "Bad ABI");
                abis.add(abi);
            }
            require(!abis.isEmpty(), "No supported ABI");
            url = j.getString("url");
            URL parsed = allowedUrl(url, qa);
            require(isQaUrl(parsed, qa) || (parsed.getHost().equals("github.com") &&
                parsed.getPath().startsWith("/SYLONG7708/Morphe/releases/download/")), "Unexpected APK origin");
        }
        public boolean compatible(int sdk, String[] deviceAbis) {
            if (sdk < minSdk) return false;
            for (String abi : deviceAbis) if (abis.contains(abi)) return true;
            return false;
        }
    }
    public static final class Release {
        public final long sequence;
        public final int clientRevision;
        public final List<Item> items;
        public final Recommendation recommendation;
        Release(long sequence, List<Item> items, Recommendation recommendation, int clientRevision) {
            this.sequence = sequence; this.items = items; this.recommendation = recommendation;
            this.clientRevision = clientRevision;
        }
    }
    /** A single response keeps the manifest and its detached signature in the same CDN generation. */
    public static final int MAX_BUNDLE = MAX_MANIFEST + 8193;
    public static final class SignedRelease {
        public final byte[] manifest, signature;
        public final Release release;
        private SignedRelease(byte[] data, byte[] sig, byte[] cert, long minimum, boolean qa) throws Exception {
            manifest = data;
            signature = sig;
            release = verify(data, sig, cert, minimum, qa);
        }
    }
    public static SignedRelease verifyBundle(byte[] bundle, byte[] cert, long minimum, boolean qa) throws Exception {
        require(bundle.length <= MAX_BUNDLE, "Release envelope too large");
        int end = 0;
        while (end < bundle.length && end <= 8192 && bundle[end] != 10) end++;
        require(end > 0 && end <= 8192 && end + 1 < bundle.length && bundle.length - end - 1 <= MAX_MANIFEST,
                "Malformed release envelope");
        return new SignedRelease(Arrays.copyOfRange(bundle, end + 1, bundle.length),
                Arrays.copyOfRange(bundle, 0, end), cert, minimum, qa);
    }
    // Manually checking immediately after publication should not reuse an old edge response.
    // One public, non-identifying minute bucket keeps repeated checks cacheable across cars.
    public static String releaseQuery(boolean manual, boolean qa, long now) {
        return manual && !qa ? "?check=" + (now / 60000L) : "";
    }
    public static SignedRelease fetchSigned(String url, byte[] cert, long minimum, boolean qa, boolean manual) throws Exception {
        String query = releaseQuery(manual, qa, System.currentTimeMillis());
        byte[] bundle;
        try {
            bundle = fetch(url + ".bundle" + query, MAX_BUNDLE, qa);
        } catch (IOException missing) {
            // An older mirror can lack the new file. Retain full verification on the legacy pair.
            return new SignedRelease(fetch(url + query, MAX_MANIFEST, qa), fetch(url + ".sig" + query, 8192, qa), cert, minimum, qa);
        }
        return verifyBundle(bundle, cert, minimum, qa);
    }
    public static boolean separateInstaller(String target, boolean companionPresent) {
        return YOUTUBE.equals(target) || (service(target) && companionPresent);
    }
    public static Release verify(byte[] bytes, byte[] signature, byte[] certificate, long minimumSequence, boolean qa) throws Exception {
        require(bytes.length > 0 && bytes.length <= MAX_MANIFEST, "Manifest size");
        require(signature.length <= 8192, "Signature size");
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(certificate)));
        verifier.update(bytes);
        require(verifier.verify(Base64.getDecoder().decode(new String(signature, StandardCharsets.US_ASCII).trim())), "Invalid release signature");
        JSONObject root = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        require(root.getInt("schema") == 1 && CHANNEL.equals(root.getString("channel")), "Unknown channel");
        JSONObject upstream = root.getJSONObject("upstream");
        require(POLICY.equals(upstream.getString("policy")) &&
            "MorpheApp/morphe-patches".equals(upstream.getString("source")), "Recommended stable policy required");
        require(Boolean.FALSE.equals(upstream.opt("prerelease")) &&
            Boolean.FALSE.equals(upstream.opt("experimental")), "Experimental releases excluded");
        Recommendation recommendation = new Recommendation(upstream.getString("patches_version"), upstream.getString("youtube_version"));
        long seq = root.getLong("sequence");
        require(seq > 0 && seq >= minimumSequence, "Release rollback");
        JSONArray packages = root.getJSONArray("packages");
        require(packages.length() == 2, "Expected the YouTube and MicroG pair");
        Set<String> names = new HashSet<>();
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < packages.length(); i++) {
            Item item = new Item(packages.getJSONObject(i), qa);
            if (YOUTUBE.equals(item.pkg)) require(item.versionName.equals(recommendation.youtubeVersion), "Unexpected YouTube base");
            else require(stableVersion(item.versionName), "Pre-release MicroG excluded");
            require(names.add(item.pkg), "Duplicate package");
            items.add(item);
        }
        // The companion is the first candidate on a fresh installation.
        require(names.contains(YOUTUBE) && names.size() == 2, "Expected one player and one companion");
        items.sort((a, b) -> service(a.pkg) ? -1 : 1);
        JSONObject client = root.optJSONObject("client");
        int revision = client != null && client.opt("revision") instanceof Number ? client.optInt("revision", 0) : 0;
        require(revision >= 0 && revision <= 10000, "Invalid recovery revision");
        return new Release(seq, Collections.unmodifiableList(items), recommendation, revision);
    }
    public static URL allowedUrl(String value, boolean qa) throws Exception {
        URI uri = new URI(value);
        require(uri.getUserInfo() == null && uri.getFragment() == null, "URL credentials or fragment");
        URL url = uri.toURL();
        if (isQaUrl(url, qa)) return url;
        String host = url.getHost().toLowerCase(Locale.ROOT);
        require("https".equals(url.getProtocol()) && (url.getPort() == -1 || url.getPort() == 443), "HTTPS required");
        require(host.equals("github.com") || host.equals("raw.githubusercontent.com") ||
            host.equals("release-assets.githubusercontent.com") || host.equals("objects.githubusercontent.com"), "Unexpected update host");
        return url;
    }
    static boolean isQaUrl(URL url, boolean qa) {
        return qa && "http".equals(url.getProtocol()) && "127.0.0.1".equals(url.getHost()) && url.getPort() == 8873;
    }
    public static HttpURLConnection connect(String address, boolean qa) throws Exception {
        return connect(address, qa, null);
    }
    public static HttpURLConnection connectRange(String address, boolean qa, long start, long end) throws Exception {
        return connect(address, qa, "bytes=" + start + "-" + end);
    }
    private static HttpURLConnection connect(String address, boolean qa, String range) throws Exception {
        URL url = allowedUrl(address, qa);
        for (int redirects = 0; redirects < 6; redirects++) {
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            configureHttps(c);
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(range == null ? 12000 : 8000);
            c.setReadTimeout(range == null ? 20000 : 8000);
            if (range != null) c.setRequestProperty("Range", range);
            c.setUseCaches(false);
            c.setRequestProperty("User-Agent", "BlueM-StandaloneUpdater/1");
            c.setRequestProperty("Accept-Encoding", "identity");
            int status;
            try { status = c.getResponseCode(); }
            catch (IOException error) { c.disconnect(); throw error; }
            if (status >= 300 && status <= 399) {
                String next = c.getHeaderField("Location");
                c.disconnect();
                require(next != null, "Missing redirect");
                url = allowedUrl(new URL(url, next).toString(), qa);
                continue;
            }
            if (status != 200 && !(range != null && status == HttpURLConnection.HTTP_PARTIAL)) {
                c.disconnect();
                throw new IOException("HTTP " + status);
            }
            return c;
        }
        throw new IOException("Too many redirects");
    }
    public static void configureHttps(HttpURLConnection connection) throws Exception {
        if (!(connection instanceof javax.net.ssl.HttpsURLConnection)) return;
        // YouTube replaces the process-wide default socket factory with SslGuard,
        // which refuses connections before MicroG is installed. Give only our
        // updater connection its own TLS context, retaining platform CA trust and
        // the HTTPS connection's normal hostname verification. Never change the
        // global factory or install a permissive TrustManager/HostnameVerifier.
        // SslGuard also inserts an SSLContext provider ahead of Android's provider;
        // merely requesting a new default TLS context inherits the same guard.
        javax.net.ssl.SSLContext tls = TlsCompatibility.platformContext("TLS");
        tls.init(null, null, null);
        ((javax.net.ssl.HttpsURLConnection) connection).setSSLSocketFactory(tls.getSocketFactory());
    }
    public static byte[] fetch(String url, int maximum, boolean qa) throws Exception {
        HttpURLConnection c = connect(url, qa);
        try (InputStream in = c.getInputStream()) { return readLimited(in, maximum); }
        finally { c.disconnect(); }
    }
    public static byte[] readLimited(InputStream in, int maximum) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) != -1;) {
            if (out.size() + n > maximum) throw new IOException("Response too large");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }
    public static String hash(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[131072];
            for (int n; (n = in.read(buffer)) != -1;) digest.update(buffer, 0, n);
        }
        return hex(digest.digest());
    }
    public static String hex(byte[] bytes) {
        StringBuilder s = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) s.append(String.format(Locale.ROOT, "%02x", b & 255));
        return s.toString();
    }
    public static void require(boolean ok, String message) {
        if (!ok) throw new SecurityException(message);
    }
    private UpdatePolicy() {}
}
