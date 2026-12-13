import java.io.*;
import java.util.*;
import java.util.zip.ZipFile;
import org.jf.dexlib2.*;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.dexlib2.formatter.DexFormatter;
import org.jf.dexlib2.iface.*;
import org.jf.dexlib2.iface.debug.LineNumber;
import org.jf.dexlib2.iface.instruction.*;
import org.jf.dexlib2.iface.reference.*;

/** Offline direct consumers in a non-obfuscated Chunks APK. No app classes are loaded. */
public final class PackagedCallers {
    private static final String BINDING = "Lorg/libtorrent4j/";
    private static final String APP = "Lio/github/gamesbyian/chunks/";
    private static final DexFormatter FORMAT = DexFormatter.INSTANCE;
    private static final Set<String> names = new HashSet<>();
    private static final SortedSet<String> symbols = new TreeSet<>();
    private static final Map<String, Set<String>> settings = new TreeMap<>();
    private static final Set<String> called = new HashSet<>();
    private static final List<String> sites = new ArrayList<>();

    private static final Set<String> metrics = new HashSet<>();
    private static final SortedSet<String> literals = new TreeSet<>();

    private static void record(String where, Reference ref) {
        if (ref instanceof MethodHandleReference handle) {
            record(where, handle.getMemberReference());
        } else if (ref instanceof CallSiteReference dynamic) {
            record(where, dynamic.getMethodHandle());
            for (var argument : dynamic.getExtraArguments()) {
                if (argument instanceof org.jf.dexlib2.iface.value.MethodHandleEncodedValue handle)
                    record(where, handle.getValue());
            }
        } else if (ref instanceof MethodReference || ref instanceof FieldReference || ref instanceof TypeReference) {
            String target = FORMAT.getReference(ref);
            int start = 0;
            while (start < target.length() && target.charAt(start) == '[') start++;
            if (target.startsWith(BINDING, start)) {
                if (ref instanceof MethodReference) called.add(target);
                sites.add(where + "\t" + target);
            }
        }
    }

    private static void scan(String dex, ClassDef type) {
        if (!names.add(type.getType())) throw new IllegalStateException("Duplicate class " + type.getType());
        boolean wrapper = type.getType().startsWith(BINDING);
        for (Method method : type.getMethods()) {
            if (wrapper && AccessFlags.NATIVE.isSet(method.getAccessFlags())) {
                if (!type.getType().equals(BINDING + "swig/libtorrent_jni;")
                        || !method.getName().matches("[A-Za-z0-9_]+")
                        || !symbols.add("Java_org_libtorrent4j_swig_libtorrent_1jni_" + method.getName().replace("_", "_1")))
                    throw new IllegalStateException("Review packaged native declaration " + method);
            }
            MethodImplementation body = method.getImplementation();
            if (body == null) continue;
            if (wrapper) {
                for (Instruction instruction : body.getInstructions()) {
                    if (instruction instanceof ReferenceInstruction op && op.getReference() instanceof FieldReference field
                            && field.getDefiningClass().startsWith(BINDING + "swig/settings_pack$")) {
                        settings.computeIfAbsent(FORMAT.getMethodDescriptor(method), k -> new TreeSet<>())
                                .add(FORMAT.getFieldDescriptor(field));
                    }
                }
                continue;
            }
            var lines = new TreeMap<Integer, Integer>();
            for (var entry : body.getDebugItems()) {
                if (entry instanceof LineNumber line) lines.put(line.getCodeAddress(), line.getLineNumber());
            }
            String caller = (type.getType().startsWith(APP) ? "app" : "other") + "\t" + dex + "\t"
                    + type.getSourceFile() + "\t" + FORMAT.getMethodDescriptor(method);
            int offset = 0;
            for (Instruction instruction : body.getInstructions()) {
                if (instruction instanceof ReferenceInstruction op) {
                    var line = lines.floorEntry(offset);
                    String where = caller + "\t" + (line == null ? "?" : line.getValue()) + "\t"
                            + offset + "\t" + op.getOpcode().name;
                    // Emit only exact inventory matches. Never dump general string constants.
                    if (op.getReference() instanceof StringReference text && metrics.contains(text.getString()))
                        literals.add(where + "\t" + text.getString());
                    record(where, op.getReference());
                    if (op instanceof DualReferenceInstruction dual) record(where, dual.getReference2());
                }
                offset += instruction.getCodeUnits();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        metrics.addAll(Arrays.asList(args).subList(1, args.length));
        if (metrics.isEmpty() || metrics.size() != args.length - 1)
            throw new IllegalArgumentException("Expected unique metric names");
        int count = 0;
        try (var apk = new ZipFile(args[0])) {
            for (var file : Collections.list(apk.entries())) {
                if (!file.getName().matches("classes([1-9][0-9]*)?[.]dex")) continue;
                count++;
                try (var stream = new BufferedInputStream(apk.getInputStream(file))) {
                    var dex = DexBackedDexFile.fromInputStream(Opcodes.forApi(35), stream);
                    for (ClassDef type : dex.getClasses()) scan(file.getName(), type);
                }
            }
        }
        if (symbols.isEmpty() || sites.stream().noneMatch(line -> line.startsWith("app\t")))
            throw new IllegalStateException("Missing named Chunks callers or engine declarations");
        symbols.forEach(symbol -> System.out.println("packaged-jni\t" + symbol));
        Collections.sort(sites);
        settings.forEach((method, fields) -> {
            if (called.contains(method))
                fields.forEach(field -> System.out.println("accessor\t" + method + "\t" + field));
        });
        literals.forEach(line -> System.out.println("metric-site\t" + line));
        System.out.println("metric-summary\t" + metrics.size() + "\t" + literals.size());
        sites.forEach(line -> System.out.println("site\t" + line));
        System.out.println("dex-summary\t" + count + "\t" + names.size() + "\t" + sites.size());
    }
}
