package rustcore;

import java.util.function.Consumer;
import java.util.stream.Collectors;

/** Also used by early mixin plugins. Keep the JDK's own parsing and default values. */
public final class RubyProperties {
    private static final String PREFIX = "ruby.";
    private static final String OLD = "rustcore.";

    private RubyProperties() {}

    public static String key(String name) {
        if (System.getProperty(name) != null) return name;
        String old = OLD + name.substring(PREFIX.length());
        return System.getProperty(old) == null ? name : old;
    }

    /** Include switches read lazily after server startup. Never log property values. */
    public static void warnLegacy(Consumer<String> warn) {
        String changes = System.getProperties().stringPropertyNames().stream()
                .filter(k -> k.startsWith(OLD))
                .sorted()
                .filter(k -> System.getProperty(PREFIX + k.substring(OLD.length())) == null)
                .map(k -> "-D" + k + " -> -D" + PREFIX + k.substring(OLD.length()))
                .collect(Collectors.joining(", "));
        if (!changes.isEmpty()) warn.accept("[ruby] Deprecated JVM options in use. Please replace " + changes);
    }
}
