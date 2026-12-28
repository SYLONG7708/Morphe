import com.sylong.bluem.update.UpdatePolicy;
import java.nio.file.*;
import java.util.*;

public final class PolicySelfTest {
    static int count;
    static void check(boolean result, String label) {
        if (!result) throw new AssertionError(label);
        count++; System.out.println("PASS " + label);
    }
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        byte[] cert = Files.readAllBytes(Path.of(args[1]));
        byte[] valid = Files.readAllBytes(root.resolve("valid.json"));
        byte[] sig = Files.readAllBytes(root.resolve("valid.json.sig"));
        UpdatePolicy.Release r = UpdatePolicy.verify(valid, sig, cert, 0, false);
        byte[] envelope = (new String(sig, java.nio.charset.StandardCharsets.US_ASCII).trim() + "\n" +
                new String(valid, java.nio.charset.StandardCharsets.UTF_8)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        UpdatePolicy.SignedRelease paired = UpdatePolicy.verifyBundle(envelope, cert, 0, false);
        check(paired.release.sequence == r.sequence && Arrays.equals(paired.manifest, valid), "single-response signed release preserves exact bytes");
        check(UpdatePolicy.releaseQuery(true, false, 120000L).equals("?check=2") &&
              UpdatePolicy.releaseQuery(true, false, 179999L).equals("?check=2") &&
              UpdatePolicy.releaseQuery(true, false, 180000L).equals("?check=3"), "manual release refresh shares the current minute");
        check(UpdatePolicy.releaseQuery(false, false, 180000L).isEmpty() &&
              UpdatePolicy.releaseQuery(true, true, 180000L).isEmpty(), "background and QA endpoints remain unchanged");
        byte[] altered = envelope.clone();
        altered[altered.length - 1] ^= 1;
        for (byte[] rejected : new byte[][]{new byte[0], new byte[]{10, 1}, new byte[8194],
                new byte[UpdatePolicy.MAX_BUNDLE+1], altered, Arrays.copyOf(envelope, envelope.length-1)}) {
            boolean refused = false;
            try { UpdatePolicy.verifyBundle(rejected, cert, 0, false); } catch (Exception expected) { refused = true; }
            check(refused, "malformed or modified release bundle rejected");
        }
        boolean replay = false;
        try { UpdatePolicy.verifyBundle(envelope, cert, r.sequence + 1, false); } catch (SecurityException expected) { replay = true; }
        check(replay, "release bundle cannot bypass rollback protection");
        check(UpdatePolicy.separateInstaller(UpdatePolicy.YOUTUBE, false), "self replacement keeps independent OS progress");
        check(UpdatePolicy.separateInstaller(UpdatePolicy.MICROG, true), "existing MicroG replacement keeps independent OS progress");
        check(!UpdatePolicy.separateInstaller(UpdatePolicy.MICROG, false), "new MicroG retains first setup callback");
        check(!UpdatePolicy.separateInstaller("other", true), "unrelated package rejected");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 13), "no regression to split CDN lookup");
        check(r.sequence >= 2026092402L && r.items.size() == 2, "signed production release accepted");
        check(r.items.get(0).pkg.equals(UpdatePolicy.MICROG), "MicroG is the first candidate on fresh setup");
        check(UpdatePolicy.installSourceAction(false, false) == UpdatePolicy.InstallSourceAction.WAIT,
            "fresh automatic update caches and waits without requesting Android Settings");
        check(UpdatePolicy.installSourceAction(false, true) == UpdatePolicy.InstallSourceAction.EXPLAIN,
            "requested install can explain source permission inside the app");
        check(UpdatePolicy.installSourceAction(true, false) == UpdatePolicy.InstallSourceAction.INSTALL,
            "authorized automatic update still uses the system installer");
        check(UpdatePolicy.installSourceAction(true, true) == UpdatePolicy.InstallSourceAction.INSTALL,
            "authorized requested update does not reopen source Settings");
        check(UpdatePolicy.awaitInstallSession(true, false, 85_000),
            "resuming after delayed Android confirmation must wait for the sealed session");
        check(UpdatePolicy.awaitInstallSession(true, true, 3_600_000),
            "session still in progress is preserved even after recovery timeout");
        check(UpdatePolicy.awaitInstallSession(false, false, 4_000),
            "missing session waits briefly for installed-package readback or final callback");
        check(!UpdatePolicy.awaitInstallSession(false, false, 45_000),
            "missing session can recover from the verified cached APK after the callback grace");
        check(!UpdatePolicy.awaitInstallSession(true, false, 3_600_000),
            "expired inactive session can be cleared before a fresh attempt");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 4), "higher APK code cannot restore legacy JS-only recovery");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 0), "missing recovery metadata cannot replace repaired APK");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 5), "legacy sandbox and reload behavior cannot replace revision 6");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 6), "silent install and browser exit cannot replace in-app update repair");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 7), "lost installer confirmation cannot replace restart recovery");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 8), "recursive SSL guard cannot replace TLS compatibility repair");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 9), "preserve exact-artifact update classification and post-install refresh");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 10), "older packages cannot remove the authenticated TV live bridge");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 11), "update cannot remove the launch updater");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 12), "cannot roll back the foreground handoff");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 14), "retain no-progress recovery");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 15), "updates must retain the embedded profile");
        check(!UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 16), "later updates retain playback-first downloads");
        check(UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 17), "current compatibility revision allowed");
        check(UpdatePolicy.preservesRecovery(UpdatePolicy.YOUTUBE, 18), "future compatible recovery revision allowed");
        check(UpdatePolicy.recentAutomaticCheck(30100, 101, true, false, false), "avoid duplicate startup request");
        check(!UpdatePolicy.recentAutomaticCheck(30101, 101, true, false, false), "new foreground visit checks again after debounce");
        check(!UpdatePolicy.recentAutomaticCheck(50, -1, true, false, false), "first foreground visit");
        check(!UpdatePolicy.recentAutomaticCheck(50, 10, true, true, false), "manual and recovery checks skip debounce");
        check(!UpdatePolicy.recentAutomaticCheck(50, 10, true, false, true), "installer callbacks skip debounce");
        check(!UpdatePolicy.recentAutomaticCheck(50, 10, false, false, false), "failed check can retry when online");
        check(!UpdatePolicy.recentAutomaticCheck(10, 50, true, false, false), "clock reset does not defer");
        check(UpdatePolicy.yieldDownload(true, true, false, true), "playback preempts automatic downloads");
        check(!UpdatePolicy.yieldDownload(false, true, false, true), "honor explicitly started download");
        check(!UpdatePolicy.yieldDownload(true, true, true, true), "manual pause is never auto-resumed");
        check(!UpdatePolicy.yieldDownload(true, false, false, true), "inactive transfer is not cancelled");
        check(!UpdatePolicy.yieldDownload(true, true, false, false), "resume at idle");
        Path sample = Files.createTempFile("bluem-profile-", ".apk");
        try {
            for (int mode = 0; mode < 4; mode++) {
                try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(Files.newOutputStream(sample))) {
                    for (String path : new String[]{"assets/dexopt/baseline.prof", "assets/dexopt/baseline.profm",
                                                   "assets/art-profile/baseline.prof"}) {
                        if (mode == 1 && path.endsWith("profm")) continue;
                        byte[] data = Arrays.copyOf((path.endsWith("profm") ? "prm" : "pro").getBytes("US-ASCII"), 32);
                        if (mode == 2) data[0] = 0;
                        java.util.zip.ZipEntry e = new java.util.zip.ZipEntry(path);
                        if (mode != 3) {
                            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                            crc.update(data);
                            e.setMethod(java.util.zip.ZipEntry.STORED); e.setSize(data.length); e.setCrc(crc.getValue());
                        }
                        out.putNextEntry(e); out.write(data); out.closeEntry();
                    }
                }
                check(UpdatePolicy.hasEmbeddedProfile(sample.toFile()) == (mode == 0), "profile archive gate " + mode);
            }
        } finally { Files.deleteIfExists(sample); }
        for (int mask = 0; mask < 32; mask++) {
            check(UpdatePolicy.mayPresent((mask&1)!=0,(mask&2)!=0,(mask&4)!=0,(mask&8)!=0,(mask&16)!=0)
                    == (mask==3), "foreground/interactive/playback/defer/duplicate gate " + mask);
        }
        check(!UpdatePolicy.isCurrentCallback(-1,-1,-1,false), "no unbound callbacks");
        check(!UpdatePolicy.isCurrentCallback(12,13,-1,true), "stale session ignored");
        check(UpdatePolicy.isCurrentCallback(12,12,-1,true), "first confirmation accepted");
        check(!UpdatePolicy.isCurrentCallback(12,12,12,true), "confirmation is never presented twice");
        check(UpdatePolicy.isCurrentCallback(12,12,12,false), "final status still accepted");
        check(!UpdatePolicy.lostConfirmation(true,true,false,false,10000), "live pending action is retained");
        check(!UpdatePolicy.lostConfirmation(true,false,true,false,10000), "active session never abandoned");
        check(!UpdatePolicy.lostConfirmation(true,false,false,true,10000), "presented session is protected");
        check(!UpdatePolicy.lostConfirmation(true,false,false,false,100), "callback delivery grace");
        check(UpdatePolicy.lostConfirmation(true,false,false,false,10000), "dead process before confirmation can recover");
        check(UpdatePolicy.preservesRecovery(UpdatePolicy.MICROG, 0), "MicroG updates remain independent of YouTube recovery revision");
        check(r.items.get(1).compatible(33,new String[]{"arm64-v8a"}), "UIS7870 Android 13 arm64 compatible");
        check(r.items.get(1).compatible(36,new String[]{"x86_64"}), "clean emulator compatible");
        check(!r.items.get(1).compatible(27,new String[]{"arm64-v8a"}), "older Android excluded");
        check(r.recommendation.youtubeVersion.equals("21.16.256"), "recommended base can be lower than experimental base");
        check(r.items.get(1).code > 2026092404L, "stable transition still increases Android version code");
        UpdatePolicy.Recommendation official = UpdatePolicy.recommended(Files.readAllBytes(root.resolve("patches-list.json")),33);
        check(official.matches(r.recommendation), "actual official metadata and signed release agree");
        String metadata = new String(Files.readAllBytes(root.resolve("patches-list.json")),java.nio.charset.StandardCharsets.UTF_8);
        try { UpdatePolicy.recommended(metadata.replace("\"isExperimental\": false","\"isExperimental\": true").getBytes(java.nio.charset.StandardCharsets.UTF_8),33); throw new AssertionError("experimental only accepted"); }
        catch (SecurityException expected) { check(true,"experimental-only upstream cannot become recommended"); }
        try { UpdatePolicy.recommended(metadata.replace("\"isExperimental\": false","\"isExperimental\": \"false\"").getBytes(java.nio.charset.StandardCharsets.UTF_8),33); throw new AssertionError("string false accepted"); }
        catch (SecurityException expected) { check(true,"untyped stable flag excluded"); }
        try { UpdatePolicy.recommended(metadata.replace("\"version\": \"1.46.0\"","\"version\": \"1.47.0-dev.1\"").getBytes(java.nio.charset.StandardCharsets.UTF_8),33); throw new AssertionError("dev accepted"); }
        catch (SecurityException expected) { check(true,"upstream prerelease excluded"); }
        check(!r.items.get(1).compatible(36,new String[]{"riscv64"}), "unsupported ABI excluded");
        try { UpdatePolicy.verify(valid,sig,cert,r.sequence+1,false); throw new AssertionError("rollback accepted"); }
        catch (SecurityException expected) { check(true,"previous channel sequence rejected"); }
        for (String name : Arrays.asList("wrong-signer","wrong-package","duplicate","cleartext","cross-repository","zero-size",
                "oversize","invalid-hash","other-channel","zero-sequence","invalid-code","tampered",
                "experimental","prerelease","untyped-experimental","dev-patches","wrong-base","missing-policy")) {
            try {
                UpdatePolicy.verify(Files.readAllBytes(root.resolve(name+".json")),Files.readAllBytes(root.resolve(name+".json.sig")),cert,0,false);
                throw new AssertionError(name + " accepted");
            } catch (SecurityException | org.json.JSONException expected) { check(true,name+" rejected"); }
        }
        for (String url : Arrays.asList("http://127.0.0.1:8873/test", "https://github.com@evil.test/x", "https://github.com:444/x",
                "file:///data/x", "https://github.com.evil.test/x", "https://github.com/x#secret")) {
            try { UpdatePolicy.allowedUrl(url,false); throw new AssertionError("unsafe URL accepted"); }
            catch (SecurityException expected) { check(true,"unsafe production URL rejected"); }
        }
        check(UpdatePolicy.allowedUrl("http://127.0.0.1:8873/test",true).getHost().equals("127.0.0.1"), "QA loopback explicit only");
        try { UpdatePolicy.readLimited(new java.io.ByteArrayInputStream(new byte[1025]),1024); throw new AssertionError("oversized body"); }
        catch (java.io.IOException expected) { check(true,"bounded network body"); }
        UpdatePolicy.Item youtube = r.items.get(1), microg = r.items.get(0);
        String[] arm64 = {"arm64-v8a", "armeabi-v7a"};
        for (int sdk : new int[]{28,29,30,31,32,33,34,35,36}) {
            check(UpdatePolicy.installedState(youtube,17,youtube.code-1,true,sdk,arm64,null) == UpdatePolicy.InstalledState.UPDATE,
                "compatible upgrade accepted on API " + sdk);
        }
        check(UpdatePolicy.installedState(youtube,17,youtube.code,true,33,arm64,youtube.sha256) == UpdatePolicy.InstalledState.CURRENT, "exact artifact current");
        check(UpdatePolicy.matchesInstalledArtifact(youtube, youtube.code, youtube.versionName, true, youtube.sha256), "installed artifact verified");
        check(!UpdatePolicy.matchesInstalledArtifact(youtube, youtube.code-1, youtube.versionName, true, youtube.sha256), "prior version cannot produce a success receipt");
        check(!UpdatePolicy.matchesInstalledArtifact(youtube, youtube.code, "other", true, youtube.sha256), "unexpected installed name cannot produce a success receipt");
        check(!UpdatePolicy.matchesInstalledArtifact(youtube, youtube.code, youtube.versionName, false, youtube.sha256), "other signer cannot produce a success receipt");
        check(!UpdatePolicy.matchesInstalledArtifact(youtube, youtube.code, youtube.versionName, true, null), "unreadable installed APK cannot produce a success receipt");
        check(!UpdatePolicy.matchesInstalledArtifact(youtube, youtube.code, youtube.versionName, true, microg.sha256), "different APK cannot produce a success receipt");
        check(UpdatePolicy.classifyInstallReadback(youtube, youtube.code, youtube.versionName, true, youtube.sha256)
            == UpdatePolicy.InstallReadback.VERIFIED, "signed exact APK records the install receipt");
        check(UpdatePolicy.classifyInstallReadback(youtube, youtube.code + 1, youtube.versionName, true, null)
            == UpdatePolicy.InstallReadback.SUPERSEDED, "newer same-signer install clears a stale pending download");
        check(UpdatePolicy.classifyInstallReadback(youtube, youtube.code, youtube.versionName, true, microg.sha256)
            == UpdatePolicy.InstallReadback.MISMATCH, "different SHA-256 at the same build still gets a mismatch");
        check(UpdatePolicy.classifyInstallReadback(youtube, youtube.code + 1, youtube.versionName, false, null)
            == UpdatePolicy.InstallReadback.MISMATCH, "another signer cannot supersede a verified pending download");
        check(UpdatePolicy.installedState(youtube,17,youtube.code,true,33,arm64,"different") == UpdatePolicy.InstalledState.DIFFERENT_BUILD, "same-code distinct APK never reported current");
        check(UpdatePolicy.installedState(youtube,8,youtube.code,true,33,arm64,"different") == UpdatePolicy.InstalledState.HELD_RECOVERY, "public 918 cannot replace repaired 918");
        check(UpdatePolicy.installedState(youtube,8,youtube.code+1,true,33,arm64,null) == UpdatePolicy.InstalledState.LOCAL_NEWER, "newer local repair retained without false current claim");
        check(UpdatePolicy.installedState(youtube,17,youtube.code-1,false,33,arm64,null) == UpdatePolicy.InstalledState.DIFFERENT_SIGNER, "wrong signer surfaced instead of current");
        check(UpdatePolicy.installedState(youtube,17,youtube.code-1,true,27,arm64,null) == UpdatePolicy.InstalledState.INCOMPATIBLE, "Android 8 rejected without false current claim");
        check(UpdatePolicy.installedState(youtube,17,youtube.code-1,true,33,new String[]{"riscv64"},null) == UpdatePolicy.InstalledState.INCOMPATIBLE, "unsupported ABI surfaced");
        check(UpdatePolicy.installedState(microg,8,microg.code-1,true,33,arm64,null) == UpdatePolicy.InstalledState.UPDATE, "MicroG upgrades independently of held YouTube");
        check(UpdatePolicy.installedState(microg,8,0,false,33,arm64,null) == UpdatePolicy.InstalledState.UPDATE, "missing MicroG may install without trusting nonexistent signer");
        byte[] targets = ("{\"version\":\"2.1.0\",\"patches\":[{\"default\":true,\"compatiblePackages\":[{\"packageName\":\"com.google.android.youtube\",\"targets\":[{\"version\":\"21.23.492\",\"minSdk\":28,\"isExperimental\":false},{\"version\":\"21.30.216\",\"minSdk\":29,\"isExperimental\":false}]}]}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        check(UpdatePolicy.recommended(targets,33).youtubeVersion.equals("21.30.216"), "device-only recommendation differs from shared channel");
        for (int sdk : new int[]{28,33,36}) check(UpdatePolicy.recommendedForChannel(targets,sdk).youtubeVersion.equals("21.23.492"), "shared channel recommendation stays consistent on API " + sdk);
        System.out.println("TOTAL " + count + " PASSED");
    }
}
