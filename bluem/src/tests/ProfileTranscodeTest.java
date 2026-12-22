package androidx.profileinstaller;

import java.io.*;
import java.util.*;
import java.util.zip.*;

/** Exercise the exact AndroidX reader packaged into the client, without signing keys. */
public final class ProfileTranscodeTest {
    public static void main(String[] args) throws Exception {
        try (ZipFile apk = new ZipFile(args[0])) {
            for (byte[] version : new byte[][] {ProfileVersion.V010_P, ProfileVersion.V015_S}) {
                DexProfileData[] data;
                try (InputStream profile = apk.getInputStream(apk.getEntry("assets/dexopt/baseline.prof"))) {
                    byte[] format = ProfileTranscoder.readHeader(profile, ProfileTranscoder.MAGIC_PROF);
                    data = ProfileTranscoder.readProfile(profile, format, "base.apk");
                }
                if (version == ProfileVersion.V015_S) {
                    try (InputStream meta = apk.getInputStream(apk.getEntry("assets/dexopt/baseline.profm"))) {
                        byte[] format = ProfileTranscoder.readHeader(meta, ProfileTranscoder.MAGIC_PROFM);
                        data = ProfileTranscoder.readMeta(meta, format, version, data);
                    }
                }
                int methods = 0;
                for (DexProfileData d : data) {
                    String key = d.dexName.substring(d.dexName.lastIndexOf('!')+1);
                    if (key.equals("base.apk")) key = "classes.dex";
                    if (apk.getEntry(key).getCrc() != d.dexChecksum ||
                            (version == ProfileVersion.V015_S && d.mTypeIdCount <= 0))
                        throw new AssertionError("Unusable AndroidX DEX record: "+key);
                    methods += d.methods.size();
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ProfileTranscoder.writeHeader(out, version);
                if (methods == 0 || !ProfileTranscoder.transcodeAndWriteBody(out, version, data)
                        || out.size() > 1_500_000) throw new AssertionError("Invalid ART profile");
                System.out.printf("AndroidX transcode PASS: %s dex=%d methods=%d bytes=%d%n",
                    new String(version, 0, 3, "US-ASCII"), data.length, methods, out.size());
            }
        }
    }
}
