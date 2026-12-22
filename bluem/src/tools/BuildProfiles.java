import app.morphe.patcher.profile.*;
import com.android.tools.smali.dexlib2.dexbacked.*;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Re-index by descriptor only after all rewriting, DEX splits and client injection. */
public final class BuildProfiles {
    private static final int HOT = 1, STARTUP = 2, POST = 4;
    private static final String CLIENT = "Lcom/sylong/bluem/update/";
    private static final String YT = "Lcom/google/android/libraries/youtube/";
    private static final Set<String> START = Set.of(
        "Lcom/google/android/apps/youtube/app/watchwhile/MainActivity;",
        CLIENT+"EntryActivity;", CLIENT+"StartupSupport;", CLIENT+"StandaloneUpdates;",
        CLIENT+"UpdateHomeEntry;", CLIENT+"SetupActivity;", CLIENT+"StartupProfile;");
    private static final Set<String> INTERACTIVE = Set.of(
        YT+"rendering/ui/pivotbar/PivotBar;", YT+"player/ui/PlayerView;",
        "Lapp/morphe/extension/youtube/patches/NavigationBarPatch;",
        CLIENT+"PlaybackRecovery;", CLIENT+"PlaybackSignals;", CLIENT+"RecoveryPolicy;",
        CLIENT+"StreamRuntime;", CLIENT+"UpdatePolicy;", CLIENT+"SystemInstaller;");
    private static final Set<String> LAUNCH = Set.of("<clinit>", "<init>", "onCreate", "onResume",
        "onStart", "onActivityResumed", "open", "attach", "init", "install", "schedule");
    private static final Set<String> FREQUENT = Set.of("onLayout", "onMeasure", "onDraw",
        "onTouchEvent", "dispatchTouchEvent", "onClick", "onTabSelected", "onNavigationButtonSelected");

    private final Map<String,Integer> methods = new HashMap<>();
    private final Set<String> classes = new HashSet<>(), covered = new HashSet<>();
    private final Set<String> retainedMethods = new HashSet<>(), retainedClasses = new HashSet<>();

    private static DexIds ids(byte[] bytes) {
        return new DexIds(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN));
    }

    private void readSource(File apk) throws Exception {
        BaselineProfile input = Objects.requireNonNull(ApkProfile.Companion.read(apk).getProfile(),
            "Missing upstream baseline profile");
        try (ZipFile zip = new ZipFile(apk)) {
            for (DexProfile p : input.getDexFiles()) {
                ZipEntry entry = zip.getEntry(p.getName());
                if (entry == null || p.getChecksum() != (int)entry.getCrc())
                    throw new IOException("Stale upstream profile: "+p.getName());
                DexIds dex = ids(zip.getInputStream(entry).readAllBytes());
                if (dex.getMethodCount() != p.getMethodCount())
                    throw new IOException("Upstream method count mismatch");
                for (int i : p.getClasses()) classes.add(dex.typeDescriptor(i));
                for (int i=0; i<p.getMethods().length; i++) {
                    int flags = p.getMethodFlags()[i];
                    if (flags <= 0 || flags > 7) throw new IOException("Unknown profile flags");
                    methods.merge(dex.methodSignature(p.getMethods()[i]), flags, (a,b) -> a|b);
                }
            }
        }
        if (classes.isEmpty() || methods.isEmpty()) throw new IOException("Empty upstream profile");
    }

    private DexProfile project(ZipFile zip, ZipEntry entry) throws Exception {
        byte[] bytes = zip.getInputStream(entry).readAllBytes();
        DexIds dex = ids(bytes);
        DexBackedDexFile file = DexBackedDexFile.fromInputStream(null,
            new BufferedInputStream(new ByteArrayInputStream(bytes)));
        BitSet types = new BitSet(), defs = new BitSet(), indices = new BitSet();
        byte[] flags = new byte[dex.getMethodCount()];
        int[] typeIds = dex.classDefTypes();
        for (int i=0; i<typeIds.length; i++) {
            String owner = dex.typeDescriptor(typeIds[i]);
            boolean keep = classes.contains(owner);
            if (keep) retainedClasses.add(owner);
            if (keep || START.contains(owner) || INTERACTIVE.contains(owner)) {
                types.set(typeIds[i]);
                defs.set(i);
            }
        }
        for (DexBackedClassDef c : file.getClasses()) {
            String owner = c.getType();
            boolean start = START.contains(owner), interactive = INTERACTIVE.contains(owner);
            for (DexBackedMethod m : c.getMethods()) {
                int id = m.getMethodIndex();
                String signature = dex.methodSignature(id);
                int mask = methods.getOrDefault(signature, 0);
                if (mask != 0) retainedMethods.add(signature);
                if ((start || interactive) && m.getImplementation() != null) {
                    covered.add(owner);
                    if (start && LAUNCH.contains(m.getName())) mask |= STARTUP;
                    else mask |= POST;
                    if (FREQUENT.contains(m.getName())) mask |= HOT;
                }
                if (mask != 0) {
                    indices.set(id);
                    flags[id] = (byte)mask;
                }
            }
        }
        if (types.isEmpty() && indices.isEmpty()) return null;
        int[] selected = indices.stream().toArray();
        byte[] packed = new byte[selected.length];
        for (int i=0; i<selected.length; i++) packed[i] = flags[selected[i]];
        return new DexProfile(entry.getName(), (int)entry.getCrc(), dex.getTypeCount(),
            dex.getMethodCount(), types.stream().toArray(), defs.stream().toArray(), selected, packed);
    }

    private void build(File source, File staged, Path out) throws Exception {
        readSource(source);
        List<DexProfile> profiles = new ArrayList<>();
        try (ZipFile zip = new ZipFile(staged)) {
            var dexes = Collections.list(zip.entries());
            dexes.removeIf(e -> !e.getName().matches("classes[0-9]*\\.dex"));
            dexes.sort(Comparator.comparingInt((ZipEntry e)->e.getName().length()).thenComparing(ZipEntry::getName));
            for (ZipEntry e : dexes) {
                DexProfile p = project(zip, e);
                if (p != null) profiles.add(p);
            }
        }
        Set<String> missing = new TreeSet<>(START);
        missing.addAll(INTERACTIVE);
        missing.removeAll(covered);
        System.out.printf("Baseline retained methods=%d/%d classes=%d/%d targets=%d dex=%d%n",
            retainedMethods.size(), methods.size(), retainedClasses.size(), classes.size(), covered.size(), profiles.size());
        if (!missing.isEmpty()) throw new IOException("Missing profile targets: "+missing);
        if (retainedMethods.size()*10 < methods.size()*9 || retainedClasses.size()*10 < classes.size()*9)
            throw new IOException("Excessive upstream profile loss");
        Map<String,byte[]> entries = new BaselineProfile(profiles).toApkEntries();
        if (!entries.keySet().equals(Set.of("assets/dexopt/baseline.prof","assets/dexopt/baseline.profm",
                "assets/art-profile/baseline.prof"))) throw new IOException("Unexpected profile assets: "+entries.keySet());
        for (var part : entries.entrySet()) {
            Path path = out.resolve(part.getKey());
            Files.createDirectories(path.getParent());
            Files.write(path, part.getValue());
        }
    }
    public static void main(String[] args) throws Exception {
        new BuildProfiles().build(new File(args[0]), new File(args[1]), Path.of(args[2]));
    }
}
