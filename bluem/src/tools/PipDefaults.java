import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11n;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22c;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.reandroid.arsc.chunk.TableBlock;
import com.reandroid.arsc.chunk.xml.ResXmlAttribute;
import com.reandroid.arsc.chunk.xml.ResXmlDocument;
import com.reandroid.arsc.chunk.xml.ResXmlElement;
import com.reandroid.arsc.value.DataType;
import com.reandroid.arsc.value.Entry;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;

/** Changes the native preference defaults without touching stored choices or PiP support. */
final class PipDefaults {
    private static final String PACKAGE = "app.morphe.android.youtube";
    private static final String PIP = "background_pip_policy_v2";
    private static final String ADAPTIVE_PIP = "background_adaptive_pip_policy";

    private record Preference(String entry, ResXmlDocument document, ResXmlAttribute defaultValue) {}
    private record Store(int index, int value, int owner, FieldReference field, boolean enabled) {}
    private record Defaults(Method method, List<Store> stores) {}

    static void patchResources(ZipFile apk, Path out) throws IOException {
        for (Preference preference : preferences(apk)) {
            if (preference.defaultValue().getData() == 0) continue;
            preference.defaultValue().setValueAsBoolean(false);
            preference.document().refreshFull();
            Path target = out.resolve(preference.entry());
            Files.createDirectories(target.getParent());
            Files.write(target, preference.document().getBytes());
        }
    }

    static void verifyResources(ZipFile apk) throws IOException {
        for (Preference preference : preferences(apk)) {
            require(preference.defaultValue().getData() == 0, "Settings switch still defaults to on");
        }
    }

    private static List<Preference> preferences(ZipFile apk) throws IOException {
        TableBlock table;
        try (InputStream input = apk.getInputStream(apk.getEntry("resources.arsc"))) {
            table = TableBlock.load(input);
        }
        List<Preference> switches = new ArrayList<>();
        Set<String> checked = new HashSet<>();
        for (String screen : List.of("general_prefs", "autoplay_prefs")) {
            Iterator<Entry> entries = table.getEntries(PACKAGE, "xml", screen);
            while (entries.hasNext()) {
                String name = entries.next().getResValue().getDataAsString();
                require(name != null && name.matches("res/(?:[A-Za-z0-9_$.-]+/)*[A-Za-z0-9_$.-]+\\.xml")
                        && !name.contains(".."), "Unexpected preference resource path");
                if (!checked.add(name)) continue;
                ResXmlDocument xml = new ResXmlDocument();
                try (InputStream input = apk.getInputStream(apk.getEntry(name))) {
                    xml.readBytes(input);
                }
                Iterator<?> elements = xml.getDocumentElement().recursiveElements();
                while (elements.hasNext()) {
                    ResXmlElement element = (ResXmlElement) elements.next();
                    ResXmlAttribute key = element.searchAttributeByResourceId(android.R.attr.key);
                    if (key == null) continue;
                    String value = key.getDataAsString();
                    if (key.getDataType().isReference()) {
                        var resource = table.getResource(key.getData());
                        Entry string = resource == null ? null : resource.get();
                        if (string != null && string.getResValue() != null) {
                            value = string.getResValue().getDataAsString();
                        }
                    }
                    if (!PIP.equals(value) && !ADAPTIVE_PIP.equals(value)) continue;
                    ResXmlAttribute defaultValue = element.searchAttributeByResourceId(android.R.attr.defaultValue);
                    require(defaultValue != null && defaultValue.getDataType() == DataType.BOOLEAN,
                            "PiP switch default is no longer a boolean");
                    switches.add(new Preference(name, xml, defaultValue));
                }
            }
        }
        require(!switches.isEmpty(), "Native PiP settings switch is missing");
        return switches;
    }

    static boolean isProvider(ClassDef type) {
        for (Method method : type.getDirectMethods()) {
            if (!method.getName().equals("<clinit>") || method.getImplementation() == null) continue;
            boolean pip = false;
            boolean adaptive = false;
            for (Instruction instruction : method.getImplementation().getInstructions()) {
                if (instruction instanceof ReferenceInstruction reference
                        && reference.getReference() instanceof StringReference value) {
                    pip |= PIP.equals(value.getString());
                    adaptive |= ADAPTIVE_PIP.equals(value.getString());
                }
            }
            if (pip && adaptive) return true;
        }
        return false;
    }

    static Method patchRuntime(ClassDef type) {
        Defaults defaults = findDefaults(type);
        Method method = defaults.method();
        MutableMethodImplementation body = new MutableMethodImplementation(method.getImplementation());
        List<Store> stores = defaults.stores();
        // Process in reverse so the saved instruction indices remain valid.
        for (int i = stores.size() - 1; i >= 0; i--) {
            Store store = stores.get(i);
            if (!store.enabled()) continue;
            int index = store.index();
            // This register is also the proto presence mask. Restore it after the boolean write.
            body.replaceInstruction(index, new BuilderInstruction11n(Opcode.CONST_4, store.value(), 0));
            body.addInstruction(index + 1, new BuilderInstruction22c(
                    Opcode.IPUT_BOOLEAN, store.value(), store.owner(), store.field()));
            body.addInstruction(index + 2, new BuilderInstruction11n(Opcode.CONST_4, store.value(), 1));
        }
        return new ImmutableMethod(method.getDefiningClass(), method.getName(), method.getParameters(),
                method.getReturnType(), method.getAccessFlags(), method.getAnnotations(),
                method.getHiddenApiRestrictions(), body);
    }

    static void verifyRuntime(ClassDef type) {
        require(findDefaults(type).stores().stream().noneMatch(Store::enabled),
                "A native PiP startup default is still on");
    }

    private static Defaults findDefaults(ClassDef type) {
        Defaults found = null;
        for (Method method : type.getDirectMethods()) {
            if (!AccessFlags.STATIC.isSet(method.getAccessFlags()) || method.getImplementation() == null
                    || method.getParameterTypes().size() != 1 || !method.getReturnType().startsWith("L")) continue;
            List<Instruction> instructions = new ArrayList<>();
            method.getImplementation().getInstructions().forEach(instructions::add);
            List<Store> stores = new ArrayList<>();
            for (int i = 0; i < instructions.size(); i++) {
                if (instructions.get(i).getOpcode() == Opcode.IPUT_BOOLEAN) {
                    stores.add(findStore(instructions, i));
                }
            }
            if (stores.isEmpty()) continue;
            require(found == null && stores.size() == 2 && stores.get(0).field().equals(stores.get(1).field()),
                    "Native PiP defaults have changed shape");
            found = new Defaults(method, stores);
        }
        require(found != null, "Native PiP startup defaults are missing");
        return found;
    }

    private static Store findStore(List<Instruction> body, int index) {
        Instruction instruction = body.get(index);
        TwoRegisterInstruction write = (TwoRegisterInstruction) instruction;
        FieldReference field = (FieldReference) ((ReferenceInstruction) instruction).getReference();
        int value = write.getRegisterA();
        int owner = write.getRegisterB();
        boolean off = index > 0 && constant(body.get(index - 1), value, 0);
        int presence = index - (off ? 2 : 1);
        require(presence >= 2 && body.get(presence).getOpcode() == Opcode.IPUT
                && body.get(presence - 1).getOpcode() == Opcode.OR_INT_2ADDR
                && body.get(presence - 2).getOpcode() == Opcode.IGET,
                "PiP protobuf presence field moved");
        TwoRegisterInstruction flagsWrite = (TwoRegisterInstruction) body.get(presence);
        TwoRegisterInstruction flagsOr = (TwoRegisterInstruction) body.get(presence - 1);
        TwoRegisterInstruction flagsRead = (TwoRegisterInstruction) body.get(presence - 2);
        FieldReference flagsField = (FieldReference) ((ReferenceInstruction) body.get(presence)).getReference();
        require(flagsWrite.getRegisterB() == owner && flagsRead.getRegisterB() == owner
                && flagsWrite.getRegisterA() == flagsOr.getRegisterA()
                && flagsWrite.getRegisterA() == flagsRead.getRegisterA()
                && flagsField.equals(((ReferenceInstruction) body.get(presence - 2)).getReference())
                && flagsField.getDefiningClass().equals(field.getDefiningClass()),
                "PiP protobuf registers no longer match");
        if (!off) {
            // The originally enabled branch uses the same literal 1 for the mask and value.
            require(value != owner && value == flagsOr.getRegisterB()
                    && body.subList(0, presence - 2).stream().anyMatch(ins -> constant(ins, value, 1)),
                    "PiP default is no longer a known constant");
        }
        return new Store(index, value, owner, field, !off);
    }

    private static boolean constant(Instruction instruction, int register, int literal) {
        return instruction.getOpcode() == Opcode.CONST_4
                && ((OneRegisterInstruction) instruction).getRegisterA() == register
                && ((NarrowLiteralInstruction) instruction).getNarrowLiteral() == literal;
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new IllegalStateException(message);
    }

    private PipDefaults() {}
}
