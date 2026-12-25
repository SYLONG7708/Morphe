import com.reandroid.arsc.chunk.xml.AndroidManifestBlock;
import com.reandroid.arsc.chunk.xml.ResXmlAttribute;
import com.reandroid.arsc.chunk.xml.ResXmlElement;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction3rc;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.*;
import com.android.tools.smali.dexlib2.iface.reference.*;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Applies the Blue M defaults, startup hooks, and signed in-app updater. */
public final class PatchApk {
    static final String MAIN = "Lcom/google/android/apps/youtube/app/watchwhile/MainActivity;";
    static final String GMS = "Lapp/morphe/extension/shared/patches/GmsCoreSupportPatch;";
    static boolean isTlsGuard(ClassDef cls) {
        if (!"Ljavax/net/ssl/SSLSocketFactory;".equals(cls.getSuperclass()) &&
            !"Ljavax/net/ssl/SSLServerSocketFactory;".equals(cls.getSuperclass())) return false;
        for (Method method : cls.getMethods()) {
            if (method.getImplementation() == null) continue;
            for (Instruction ins : method.getImplementation().getInstructions()) {
                if (!(ins instanceof ReferenceInstruction)) continue;
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (ref instanceof StringReference && "Unable to find a default SSL provider.".equals(((StringReference) ref).getString())) return true;
            }
        }
        return false;
    }
    static Method redirect(Method method, String owner, String name) {
        int registers = method.getParameterTypes().size(); // all these static hooks use reference parameters
        MutableMethodImplementation body = new MutableMethodImplementation(registers);
        body.addInstruction(new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, 0, registers,
            new ImmutableMethodReference(owner, name, method.getParameterTypes(), "V")));
        body.addInstruction(new BuilderInstruction10x(Opcode.RETURN_VOID));
        return new ImmutableMethod(method.getDefiningClass(), method.getName(), method.getParameters(),
            method.getReturnType(), method.getAccessFlags(), method.getAnnotations(), method.getHiddenApiRestrictions(), body);
    }
    static boolean launcherAlias(ResXmlElement element) {
        java.util.Iterator<ResXmlElement> filters = element.getElements("intent-filter");
        while (filters.hasNext()) {
            java.util.Iterator<ResXmlElement> categories = filters.next().getElements("category");
            while (categories.hasNext()) {
                ResXmlAttribute value = categories.next().searchAttributeByResourceId(android.R.attr.name);
                if (value != null && "android.intent.category.LAUNCHER".equals(value.getDataAsString())) return true;
            }
        }
        return false;
    }

    private static void routeLauncher(ResXmlElement app) {
        String entryName = "com.sylong.bluem.update.EntryActivity";
        ResXmlElement entry = app.newElementAt(0, "activity");
        entry.getOrCreateAndroidAttribute("name", android.R.attr.name).setDataAsString(entryName);
        entry.getOrCreateAndroidAttribute("exported", android.R.attr.exported).setValueAsBoolean(false);
        entry.getOrCreateAndroidAttribute("theme", android.R.attr.theme).setDataType(android.util.TypedValue.TYPE_REFERENCE);
        entry.getOrCreateAndroidAttribute("theme", android.R.attr.theme).setData(android.R.style.Theme_NoDisplay);
        java.util.Iterator<ResXmlElement> aliases = app.getElements("activity-alias");
        while (aliases.hasNext()) {
            ResXmlElement alias = aliases.next();
            ResXmlAttribute target = alias.searchAttributeByResourceId(android.R.attr.targetActivity);
            if (target != null && "com.google.android.apps.youtube.app.watchwhile.MainActivity".equals(target.getDataAsString())
                    && launcherAlias(alias)) target.setDataAsString(entryName);
        }
    }

    static void patchManifest(AndroidManifestBlock m, int code, String versionName, boolean qa) {
        if (!"app.morphe.android.youtube".equals(m.getPackageName())) throw new IllegalArgumentException("Wrong base package");
        int icon = m.getIconResourceId();
        ResXmlElement manifest = m.getManifestElement();
        manifest.getOrCreateAndroidAttribute("versionCode", android.R.attr.versionCode).setDataType(android.util.TypedValue.TYPE_INT_DEC);
        manifest.getOrCreateAndroidAttribute("versionCode", android.R.attr.versionCode).setData(code);
        manifest.getOrCreateAndroidAttribute("versionName", android.R.attr.versionName).setDataAsString(versionName);
        for (String permission : List.of("android.permission.REQUEST_INSTALL_PACKAGES",
                "android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION", "android.permission.ACCESS_NETWORK_STATE")) {
            if (!m.getUsesPermissions().contains(permission)) {
                ResXmlElement element = manifest.newElement("uses-permission");
                element.getOrCreateAndroidAttribute("name", android.R.attr.name).setDataAsString(permission);
            }
        }
        ResXmlElement app = m.getApplicationElement();
        routeLauncher(app);
        ResXmlElement setup = app.newElement("activity");
        setup.getOrCreateAndroidAttribute("name", android.R.attr.name).setDataAsString("com.sylong.bluem.update.SetupActivity");
        setup.getOrCreateAndroidAttribute("exported", android.R.attr.exported).setValueAsBoolean(false);
        // Keep the center above the player. Only the system installer owns a separate task.
        ResXmlElement visibility = manifest.newElement("queries");
        for (String installer : List.of("com.android.packageinstaller", "com.google.android.packageinstaller")) {
            visibility.newElement("package").getOrCreateAndroidAttribute("name", android.R.attr.name)
                    .setDataAsString(installer);
        }
        setup.getOrCreateAndroidAttribute("theme", android.R.attr.theme).setDataType(android.util.TypedValue.TYPE_REFERENCE);
        setup.getOrCreateAndroidAttribute("theme", android.R.attr.theme).setData(android.R.style.Theme_Material_NoActionBar);
        ResXmlElement provider = app.newElement("provider");
        provider.getOrCreateAndroidAttribute("name", android.R.attr.name).setDataAsString("com.sylong.bluem.update.UpdateProvider");
        provider.getOrCreateAndroidAttribute("authorities", android.R.attr.authorities).setDataAsString("app.morphe.android.youtube.bluem.updates");
        provider.getOrCreateAndroidAttribute("exported", android.R.attr.exported).setValueAsBoolean(false);
        provider.getOrCreateAndroidAttribute("grantUriPermissions", android.R.attr.grantUriPermissions).setValueAsBoolean(true);
        ResXmlElement receiver = app.newElement("receiver");
        receiver.getOrCreateAndroidAttribute("name", android.R.attr.name).setDataAsString("com.sylong.bluem.update.InstallResultReceiver");
        receiver.getOrCreateAndroidAttribute("exported", android.R.attr.exported).setValueAsBoolean(false);
        ResXmlElement meta = app.newElement("meta-data");
        meta.getOrCreateAndroidAttribute("name", android.R.attr.name).setDataAsString("com.sylong.bluem.UPDATE_CLIENT_REVISION");
        meta.getOrCreateAndroidAttribute("value", android.R.attr.value).setDataAsString("17");
        PatchLiveBridgeManifest.apply(m, qa);
        if (qa) {
            ResXmlElement qaReceiver = app.newElement("receiver");
            qaReceiver.getOrCreateAndroidAttribute("name", android.R.attr.name).setDataAsString("com.sylong.bluem.update.QaReceiver");
            qaReceiver.getOrCreateAndroidAttribute("exported", android.R.attr.exported).setValueAsBoolean(true);
            qaReceiver.getOrCreateAndroidAttribute("permission", android.R.attr.permission).setDataAsString("android.permission.DUMP");
            // Local QA only; production preserves the original network security policy.
            app.removeAttributesWithId(android.R.attr.networkSecurityConfig);
            app.getOrCreateAndroidAttribute("usesCleartextTraffic", android.R.attr.usesCleartextTraffic).setValueAsBoolean(true);
        }
        m.refreshFull();
        if (icon == 0 || m.getIconResourceId() != icon) throw new IllegalStateException("Icon reference changed");
    }
    public static void main(String[] args) throws Exception {
        Path out = Path.of(args[1]);
        Files.createDirectories(out);
        try (ZipFile apk = new ZipFile(args[0])) {
            AndroidManifestBlock m = AndroidManifestBlock.load(apk.getInputStream(apk.getEntry("AndroidManifest.xml")));
            patchManifest(m, Integer.parseInt(args[2]), args[3], Boolean.parseBoolean(args[4]));
            try (OutputStream manifestOut = Files.newOutputStream(out.resolve("AndroidManifest.xml"))) { m.writeBytes(manifestOut); }
            PipDefaults.patchResources(apk, out);
            DarkThemeDefaults.Binding theme = DarkThemeDefaults.find(apk);
            DarkThemeDefaults.resources(apk, out);
            int themeDefaults = 0;
            int hits = 0, gmsHooks = 0, tlsHooks = 0, tlsClasses = 0, pipProviders = 0;
            int nextDexIndex = 1;
            for (ZipEntry entry : Collections.list(apk.entries())) {
                String name = entry.getName();
                if (!name.matches("classes[0-9]*\\.dex")) continue;
                int index = name.equals("classes.dex") ? 1 : Integer.parseInt(name.substring(7, name.length() - 4));
                nextDexIndex = Math.max(nextDexIndex, index + 1);
            }
            for (ZipEntry entry : Collections.list(apk.entries())) {
                if (!entry.getName().matches("classes[0-9]*\\.dex")) continue;
                DexBackedDexFile dex;
                try (InputStream in = new BufferedInputStream(apk.getInputStream(entry))) {
                    dex = DexBackedDexFile.fromInputStream(null, in);
                }
                List<ClassDef> replacements = new ArrayList<>();
                boolean changed = false;
                for (ClassDef main : dex.getClasses()) {
                boolean tlsGuard = isTlsGuard(main);
                if (tlsGuard) tlsClasses++;
                boolean pipProvider = PipDefaults.isProvider(main);
                boolean appearanceDefaults = theme.matches(main);
                if (!main.getType().equals(MAIN) && !main.getType().equals(GMS) && !tlsGuard && !pipProvider && !appearanceDefaults) {
                    replacements.add(main);
                    continue;
                }
                Method pipDefault = pipProvider ? PipDefaults.patchRuntime(main) : null;
                if (pipProvider) pipProviders++;
                List<Method> methods = new ArrayList<>();
                for (Method method : main.getMethods()) {
                    Method appearance = appearanceDefaults ? DarkThemeDefaults.patch(method, theme) : method;
                    if (appearance != method) {
                        methods.add(appearance);
                        themeDefaults++; changed = true;
                    } else if (method.equals(pipDefault)) {
                        methods.add(pipDefault);
                        changed = true;
                    } else if (tlsGuard && method.getImplementation() != null) {
                        MutableMethodImplementation body = new MutableMethodImplementation(method.getImplementation());
                        boolean rewrittenTls = false;
                        for (int i = 0; i < body.getInstructions().size(); i++) {
                            Instruction instruction = body.getInstructions().get(i);
                            if (!(instruction instanceof ReferenceInstruction)) continue;
                            Reference ref = ((ReferenceInstruction) instruction).getReference();
                            if (!(ref instanceof MethodReference)) continue;
                            MethodReference called = (MethodReference) ref;
                            if (!called.getDefiningClass().equals("Ljavax/net/ssl/SSLContext;") ||
                                !called.getName().equals("getInstance") ||
                                !called.getParameterTypes().toString().equals("[Ljava/lang/String;]")) continue;
                            ImmutableMethodReference replacement = new ImmutableMethodReference(
                                "Lcom/sylong/bluem/update/TlsCompatibility;", "context", List.of("Ljava/lang/String;"), "Ljavax/net/ssl/SSLContext;");
                            if (instruction.getOpcode() == Opcode.INVOKE_STATIC && instruction instanceof FiveRegisterInstruction) {
                                FiveRegisterInstruction call = (FiveRegisterInstruction) instruction;
                                body.replaceInstruction(i, new BuilderInstruction35c(Opcode.INVOKE_STATIC,
                                    call.getRegisterCount(),call.getRegisterC(),call.getRegisterD(),call.getRegisterE(),call.getRegisterF(),call.getRegisterG(),replacement));
                            } else if (instruction.getOpcode() == Opcode.INVOKE_STATIC_RANGE && instruction instanceof RegisterRangeInstruction) {
                                RegisterRangeInstruction call = (RegisterRangeInstruction) instruction;
                                body.replaceInstruction(i,new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE,call.getStartRegister(),call.getRegisterCount(),replacement));
                            } else throw new IllegalStateException("Unexpected TLS factory invocation");
                            rewrittenTls = true; tlsHooks++; changed = true;
                        }
                        methods.add(rewrittenTls ? new ImmutableMethod(method.getDefiningClass(),method.getName(),method.getParameters(),
                            method.getReturnType(),method.getAccessFlags(),method.getAnnotations(),method.getHiddenApiRestrictions(),body) : method);
                    } else if (main.getType().equals(GMS)) {
                        if (method.getName().equals("open") && method.getParameterTypes().toString().equals("[Landroid/app/Activity;, Ljava/lang/String;]")) {
                            methods.add(redirect(method, "Lcom/sylong/bluem/update/StartupSupport;", "open")); gmsHooks++; changed = true;
                        } else if (method.getName().equals("checkForMicroGUpdate") && method.getParameterTypes().toString().equals("[Landroid/app/Activity;]")) {
                            methods.add(redirect(method, "Lcom/sylong/bluem/update/StandaloneUpdates;", "checkMicroG")); gmsHooks++; changed = true;
                        } else if (method.getName().equals("openGmsCoreDisableBatteryOptimizationsIntent") && method.getParameterTypes().toString().equals("[Landroid/app/Activity;]")) {
                            methods.add(redirect(method, "Lcom/sylong/bluem/update/StartupSupport;", "openBatterySettings")); gmsHooks++; changed = true;
                        } else methods.add(method);
                    } else if (method.getName().equals("onCreate") && method.getParameterTypes().toString().equals("[Landroid/os/Bundle;]")) {
                        MutableMethodImplementation body = new MutableMethodImplementation(method.getImplementation());
                        body.addInstruction(0, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE,
                            body.getRegisterCount() - 2, 1, new ImmutableMethodReference(
                            "Lcom/sylong/bluem/update/StandaloneUpdates;", "attach", List.of("Landroid/app/Activity;"), "V")));
                        methods.add(new ImmutableMethod(method.getDefiningClass(), method.getName(), method.getParameters(),
                            method.getReturnType(), method.getAccessFlags(), method.getAnnotations(), method.getHiddenApiRestrictions(), body));
                        hits++;
                        changed = true;
                    } else methods.add(method);
                }
                replacements.add(new ImmutableClassDef(main.getType(), main.getAccessFlags(), main.getSuperclass(),
                    main.getInterfaces(), main.getSourceFile(), main.getAnnotations(), main.getFields(), methods));
                }
                if (!changed) continue;
                nextDexIndex = DexPartitionWriter.write(out, entry.getName(), nextDexIndex,
                        dex.getOpcodes(), replacements);
                System.out.println("Patched update/startup hooks in " + entry.getName());
            }
            if (themeDefaults != 1) throw new IllegalStateException("Expected one native dark appearance default");
            if (pipProviders != 1) throw new IllegalStateException("Expected one native PiP default provider, got " + pipProviders);
            if (hits != 1) throw new IllegalStateException("Expected one lifecycle hook, got " + hits);
            if (gmsHooks != 3) throw new IllegalStateException("Expected three MicroG startup hooks, got " + gmsHooks);
            if (tlsClasses != 2 || tlsHooks != 2) throw new IllegalStateException("Expected two TLS guard backends; got classes="+tlsClasses+" calls="+tlsHooks);
        }
    }
}
