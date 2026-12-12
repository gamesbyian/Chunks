import java.lang.reflect.*;
import java.util.*;
import java.util.jar.JarFile;
import org.libtorrent4j.LibTorrent;
import org.libtorrent4j.StatsMetric;

/** Emit normalized binding and runtime facts. Never constructs a session or reads user state. */
public final class NativeSurface {
    private static final SortedSet<String> rows = new TreeSet<>();

    public static void main(String[] args) throws Exception {
        try (var jar = new JarFile(args[0])) {
            for (var entry : Collections.list(jar.entries())) {
                String path = entry.getName();
                if (!path.startsWith("org/libtorrent4j/") || !path.endsWith(".class")) continue;
                String name = path.substring(0, path.length() - 6).replace('/', '.');
                Class<?> type = Class.forName(name, false, NativeSurface.class.getClassLoader());
                for (Method method : type.getDeclaredMethods()) {
                    if (Modifier.isNative(method.getModifiers())) {
                        if (!name.equals("org.libtorrent4j.swig.libtorrent_jni")
                                || !method.getName().matches("[A-Za-z0-9_]+"))
                            throw new IllegalStateException("Review JNI naming for " + method);
                        String symbol = "Java_org_libtorrent4j_swig_libtorrent_1jni_" +
                                method.getName().replace("_", "_1");
                        if (!rows.add("jni\t" + symbol)) throw new IllegalStateException("Overload " + symbol);
                    }
                    if (Modifier.isPublic(type.getModifiers()) && Modifier.isPublic(method.getModifiers()))
                        rows.add("method\t" + method);
                }
                if (!Modifier.isPublic(type.getModifiers())) continue;
                for (Constructor<?> constructor : type.getConstructors()) rows.add("constructor\t" + constructor);
                for (Field field : type.getDeclaredFields()) {
                    if (!Modifier.isPublic(field.getModifiers())) continue;
                    rows.add("field\t" + field);
                    if (!Modifier.isStatic(field.getModifiers())) continue;
                    if (name.matches("org[.]libtorrent4j[.]swig[.]settings_pack[$](int|bool|string)_types")
                            && field.getType() == type)
                        rows.add("setting\t" + type.getSimpleName() + "\t" + field.getName() +
                                "\t" + type.getMethod("swigValue").invoke(field.get(null)));
                    if (type.getSimpleName().endsWith("Flags")) rows.add("flag\t" + name + "." + field.getName());
                }
            }
        }
        rows.add("engine\t" + LibTorrent.version() + "\t" + LibTorrent.opensslVersion());
        for (StatsMetric metric : LibTorrent.sessionStatsMetrics()) {
            if (LibTorrent.findMetricIdx(metric.name) != metric.valueIndex)
                throw new IllegalStateException("Metric index mismatch for " + metric.name);
            rows.add("metric\t" + metric.name + "\t" + metric.valueIndex + "\t" + metric.type);
        }
        rows.forEach(System.out::println);
    }
}
