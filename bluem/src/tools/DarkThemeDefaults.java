import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11n;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22c;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction31c;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.*;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference;
import com.reandroid.arsc.chunk.xml.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Set native defaults. The stored preference reader and migration keep their original behavior. */
final class DarkThemeDefaults {
    private static final String BOOLEAN_KEY = "app_theme_dark";
    private static final String APPEARANCE_KEY = "app_theme_appearance";
    private static final String DARK = "APPEARANCE_DARK";
    private static final String SYSTEM = "APPEARANCE_SYSTEM";

    record Binding(ImmutableFieldReference appearance, ImmutableFieldReference legacy) {
        boolean matches(ClassDef type) { return type.getType().equals(appearance.getDefiningClass()); }
    }

    private static String string(Instruction instruction) {
        return instruction instanceof ReferenceInstruction r && r.getReference() instanceof StringReference s
                ? s.getString() : "";
    }

    private static ImmutableFieldReference destination(Instruction instruction, Opcode opcode, String type) {
        if (instruction.getOpcode() != opcode || !(instruction instanceof ReferenceInstruction r)
                || !(r.getReference() instanceof FieldReference field) || !field.getType().equals(type)) return null;
        return ImmutableFieldReference.of(field);
    }

    static Binding find(ZipFile apk) throws IOException {
        Set<Binding> matches = new HashSet<>();
        for (ZipEntry entry : Collections.list(apk.entries())) {
            if (!entry.getName().matches("classes[0-9]*\\.dex")) continue;
            try (InputStream in = new BufferedInputStream(apk.getInputStream(entry))) {
                DexBackedDexFile dex = DexBackedDexFile.fromInputStream(null, in);
                for (ClassDef type : dex.getClasses()) for (Method method : type.getMethods()) {
                    if (method.getImplementation() == null) continue;
                    int legacyAt = -1, appearanceAt = -1, offset = 0;
                    for (Instruction insn : method.getImplementation().getInstructions()) {
                        String value = string(insn);
                        if (BOOLEAN_KEY.equals(value)) legacyAt = offset;
                        if (APPEARANCE_KEY.equals(value)) appearanceAt = offset;
                        offset++;
                    }
                    if (legacyAt < 0 || appearanceAt <= legacyAt || appearanceAt - legacyAt > 24) continue;
                    List<Instruction> body = new ArrayList<>();
                    method.getImplementation().getInstructions().forEach(body::add);
                    ImmutableFieldReference legacy = null;
                    for (Instruction op : body.subList(legacyAt + 1, appearanceAt)) {
                        ImmutableFieldReference field = destination(op, Opcode.IPUT_BOOLEAN, "Z");
                        if (field != null) legacy = field;
                    }
                    if (legacy == null) continue;
                    for (int i = appearanceAt + 1; i < Math.min(body.size(), appearanceAt + 20); i++) {
                        ImmutableFieldReference appearance = destination(body.get(i), Opcode.IPUT_OBJECT, "Ljava/lang/String;");
                        if (appearance == null || !appearance.getDefiningClass().equals(legacy.getDefiningClass())) continue;
                        matches.add(new Binding(appearance, legacy));
                        break;
                    }
                }
            }
        }
        if (matches.size() != 1)
            throw new IllegalStateException("Native appearance preference binding changed: " + matches.size());
        return matches.iterator().next();
    }

    private static boolean ownNoArgConstructor(Method method) {
        return method.getName().equals("<init>") && method.getParameterTypes().isEmpty()
                && method.getImplementation() != null;
    }

    static Method patch(Method method, Binding fields) {
        if (!ownNoArgConstructor(method)) return method;
        MutableMethodImplementation body = new MutableMethodImplementation(method.getImplementation());
        List<? extends Instruction> instructions = body.getInstructions();
        if (instructions.size() != 4 || !SYSTEM.equals(string(instructions.get(1)))
                || !fields.appearance().equals(destination(instructions.get(2), Opcode.IPUT_OBJECT, "Ljava/lang/String;"))
                || instructions.get(3).getOpcode() != Opcode.RETURN_VOID)
            throw new IllegalStateException("Native appearance default constructor changed");
        TwoRegisterInstruction store = (TwoRegisterInstruction) instructions.get(2);
        int value = store.getRegisterA(), receiver = store.getRegisterB();
        if (((OneRegisterInstruction) instructions.get(1)).getRegisterA() != value)
            throw new IllegalStateException("Native appearance default register changed");
        body.replaceInstruction(1, new BuilderInstruction31c(Opcode.CONST_STRING_JUMBO, value,
                new ImmutableStringReference(DARK)));
        body.addInstruction(3, new BuilderInstruction11n(Opcode.CONST_4, value, 1));
        body.addInstruction(4, new BuilderInstruction22c(Opcode.IPUT_BOOLEAN, value, receiver, fields.legacy()));
        return new ImmutableMethod(method.getDefiningClass(), method.getName(), method.getParameters(),
                method.getReturnType(), method.getAccessFlags(), method.getAnnotations(),
                method.getHiddenApiRestrictions(), body);
    }

    private static void visit(ResXmlElement element, List<ResXmlAttribute> result) {
        ResXmlAttribute key = element.searchAttributeByResourceId(android.R.attr.key);
        if (key != null && BOOLEAN_KEY.equals(key.getDataAsString())) {
            ResXmlAttribute value = element.searchAttributeByResourceId(android.R.attr.defaultValue);
            if (value == null) throw new IllegalStateException("Native dark switch default missing");
            result.add(value);
        }
        Iterator<?> children = element.getElements();
        while (children.hasNext()) visit((ResXmlElement) children.next(), result);
    }

    static void resources(ZipFile apk, Path output) throws IOException {
        int count = 0;
        String utf16Key = String.join("\0", BOOLEAN_KEY.split(""));
        for (ZipEntry entry : Collections.list(apk.entries())) {
            if (!entry.getName().startsWith("res/") || !entry.getName().endsWith(".xml")) continue;
            Path destination = output == null ? null : output.resolve(entry.getName()).normalize();
            if (destination != null && !destination.startsWith(output))
                throw new IllegalStateException("Invalid theme resource path");
            byte[] bytes;
            // Both PiP and appearance preferences can share one settings document.
            if (destination != null && Files.isRegularFile(destination)) bytes = Files.readAllBytes(destination);
            else try (InputStream in = apk.getInputStream(entry)) { bytes = in.readAllBytes(); }
            String raw = new String(bytes, StandardCharsets.ISO_8859_1);
            if (!raw.contains(BOOLEAN_KEY) && !raw.contains(utf16Key)) continue;
            ResXmlDocument xml = new ResXmlDocument();
            xml.readBytes(new ByteArrayInputStream(bytes));
            List<ResXmlAttribute> fields = new ArrayList<>();
            visit(xml.getDocumentElement(), fields);
            if (fields.isEmpty()) continue;
            count += fields.size();
            for (ResXmlAttribute field : fields) {
                if (output == null) {
                    if (!field.getDataAsBoolean()) throw new IllegalStateException("Native switch default is not dark");
                } else field.setData(-1);
            }
            if (output != null) {

                Files.createDirectories(destination.getParent());
                try (OutputStream out = Files.newOutputStream(destination)) { xml.writeBytes(out); }
            }
        }
        if (count != 1) throw new IllegalStateException("Native theme preference resource changed: " + count);
    }

    static void verify(ZipFile apk) throws IOException {
        Binding fields = find(apk);
        int verified = 0;
        for (ZipEntry entry : Collections.list(apk.entries())) {
            if (!entry.getName().matches("classes[0-9]*\\.dex")) continue;
            try (InputStream in = new BufferedInputStream(apk.getInputStream(entry))) {
                DexBackedDexFile dex = DexBackedDexFile.fromInputStream(null, in);
                for (ClassDef type : dex.getClasses()) {
                    if (!fields.matches(type)) continue;
                    for (Method method : type.getMethods()) {
                        if (!ownNoArgConstructor(method)) continue;
                        List<Instruction> ops = new ArrayList<>();
                        method.getImplementation().getInstructions().forEach(ops::add);
                        if (ops.size() != 6 || !DARK.equals(string(ops.get(1)))
                                || !fields.appearance().equals(destination(ops.get(2), Opcode.IPUT_OBJECT, "Ljava/lang/String;"))
                                || !(ops.get(3) instanceof NarrowLiteralInstruction n) || n.getNarrowLiteral() != 1
                                || !fields.legacy().equals(destination(ops.get(4), Opcode.IPUT_BOOLEAN, "Z")))
                            throw new IllegalStateException("Packaged native appearance defaults are not dark");
                        verified++;
                    }
                }
            }
        }
        if (verified != 1) throw new IllegalStateException("Expected one packaged dark appearance constructor");
        resources(apk, null);
        System.out.println("Native dark appearance default PASS: modern and legacy defaults; saved values retained");
    }
}

